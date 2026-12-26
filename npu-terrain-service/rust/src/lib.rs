//! 地形 NPU worker：QNN 2.53.0 HTP v75 + ONNX Runtime（load-dynamic），通过 JNI 暴露。
//! Java 前台服务负责 TCP；这个 crate 持有唯一的 HTP 会话。

use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jfloatArray, jint, jlong, jstring};
use jni::JNIEnv;
use ort::environment::Environment;
use ort::ep::qnn::PerformanceMode;
use ort::ep::QNN;
use ort::session::builder::GraphOptimizationLevel;
use ort::session::Session;
use ort::value::Tensor;

const SZ: usize = 64;
const COND: usize = 15;
const P: usize = SZ * SZ;
const STEPS_MAX: i32 = 128;

fn adsp_path(lib_dir: &str) -> String {
    format!("{lib_dir};/odm/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp")
}

static ENV: OnceLock<Arc<Environment>> = OnceLock::new();

fn open_env(lib_dir: &str) -> Result<Arc<Environment>, String> {
    if let Some(env) = ENV.get() {
        return Ok(env.clone());
    }
    std::env::set_var("ADSP_LIBRARY_PATH", adsp_path(lib_dir));
    let ort_lib = format!("{lib_dir}/libonnxruntime.so");
    let env = ort::init_from(&ort_lib)
        .map_err(|e| format!("load ORT dylib: {e}"))?
        .build()
        .map_err(|e| format!("create ORT env: {e}"))?;
    Ok(ENV.get_or_init(|| Arc::new(env)).clone())
}

fn htp_arch() -> u32 {
    std::env::var("NPUD_HTP_ARCH").ok().and_then(|v| v.parse().ok()).unwrap_or(75)
}

fn build_session(env: &Environment, lib_dir: &str, model_path: &str) -> Result<Session, String> {
    let backend_lib = format!("{lib_dir}/libQnnHtp.so");
    Session::builder(env)
        .map_err(|e| format!("builder: {e}"))?
        .with_optimization_level(GraphOptimizationLevel::Level3)
        .map_err(|e| format!("opt: {e}"))?
        .with_execution_providers([QNN::default()
            .with_backend_path(&backend_lib)
            .with_htp_arch(htp_arch())
            .with_performance_mode(PerformanceMode::Burst)
            .build()])
        .map_err(|e| format!("QNN EP: {e}"))?
        .with_config_entry("session.disable_cpu_ep_fallback", "1")
        .map_err(|e| format!("config: {e}"))?
        .commit_from_file(model_path)
        .map_err(|e| format!("commit: {e}"))
}

struct Worker {
    session: Mutex<Session>,
    info: String,
}

static WORKER: OnceLock<Result<Worker, String>> = OnceLock::new();

fn next_u64(s: &mut u64) -> u64 {
    *s = s.wrapping_add(0x9E3779B97F4A7C15);
    let mut z = *s;
    z = (z ^ (z >> 30)).wrapping_mul(0xBF58476D1CE4E5B9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94D049BB133111EB);
    z ^ (z >> 31)
}

fn gaussian(seed: u64) -> Vec<f32> {
    let mut s = seed ^ 0xD1B54A32D192ED03;
    let mut out = Vec::with_capacity(P);
    while out.len() < P {
        let a = ((next_u64(&mut s) >> 11) as f64 + 1.0) / (1u64 << 53) as f64;
        let b = ((next_u64(&mut s) >> 11) as f64) / (1u64 << 53) as f64;
        let r = (-2.0 * a.ln()).sqrt();
        let th = 2.0 * std::f64::consts::PI * b;
        out.push((r * th.cos()) as f32);
        if out.len() < P {
            out.push((r * th.sin()) as f32);
        }
    }
    out
}

fn fill_time(planes: &mut [f32], n: usize, t: f32) {
    let q = n * n;
    let t2 = t * t;
    let t3 = t2 * t;
    for i in 0..q {
        planes[i] = t;
        planes[q + i] = t2;
        planes[2 * q + i] = t3;
    }
}

fn run_step(session: &mut Session, x: &[f32], cond: &[f32], t: f32) -> Result<Vec<f32>, String> {
    let mut t0 = vec![0.0f32; 3 * P];
    let mut t1 = vec![0.0f32; 3 * (P / 4)];
    let mut t2 = vec![0.0f32; 3 * (P / 16)];
    let mut t3 = vec![0.0f32; 3 * (P / 64)];
    fill_time(&mut t0, SZ, t);
    fill_time(&mut t1, SZ / 2, t);
    fill_time(&mut t2, SZ / 4, t);
    fill_time(&mut t3, SZ / 8, t);
    let inp = Tensor::from_array((vec![1usize, 1, SZ, SZ], x.to_vec()))
        .map_err(|e| format!("input tensor: {e}"))?;
    let condt = Tensor::from_array((vec![1usize, COND, SZ, SZ], cond.to_vec()))
        .map_err(|e| format!("cond tensor: {e}"))?;
    let t0t = Tensor::from_array((vec![1usize, 3, SZ, SZ], t0))
        .map_err(|e| format!("t0 tensor: {e}"))?;
    let t1t = Tensor::from_array((vec![1usize, 3, SZ / 2, SZ / 2], t1))
        .map_err(|e| format!("t1 tensor: {e}"))?;
    let t2t = Tensor::from_array((vec![1usize, 3, SZ / 4, SZ / 4], t2))
        .map_err(|e| format!("t2 tensor: {e}"))?;
    let t3t = Tensor::from_array((vec![1usize, 3, SZ / 8, SZ / 8], t3))
        .map_err(|e| format!("t3 tensor: {e}"))?;
    let outputs = session
        .run(ort::inputs!["inp" => &inp, "cond" => &condt, "t0" => &t0t, "t1" => &t1t, "t2" => &t2t, "t3" => &t3t])
        .map_err(|e| format!("run: {e}"))?;
    let (_shape, data) = outputs[0]
        .try_extract_tensor::<f32>()
        .map_err(|e| format!("extract: {e}"))?;
    if data.len() != P {
        return Err(format!("unexpected output len {}", data.len()));
    }
    Ok(data.to_vec())
}

fn run_sampler(session: &mut Session, x: &[f32], cond: &[f32]) -> Result<Vec<f32>, String> {
    let inp = Tensor::from_array((vec![1usize, 1, SZ, SZ], x.to_vec()))
        .map_err(|e| format!("noise tensor: {e}"))?;
    let cnd = Tensor::from_array((vec![1usize, COND, SZ, SZ], cond.to_vec()))
        .map_err(|e| format!("cond tensor: {e}"))?;
    let outputs = session
        .run(ort::inputs!["noise" => &inp, "cond" => &cnd])
        .map_err(|e| format!("run sampler: {e}"))?;
    let (_shape, data) = outputs[0]
        .try_extract_tensor::<f32>()
        .map_err(|e| format!("extract sampler: {e}"))?;
    if data.len() != P {
        return Err(format!("unexpected sampler output len {}", data.len()));
    }
    Ok(data.to_vec())
}

fn init_impl(lib_dir: &str, model_path: &str) -> Result<Worker, String> {
    let env = open_env(lib_dir)?;
    let t0 = std::time::Instant::now();
    let mut session = build_session(&env, lib_dir, model_path)?;
    let session_ms = t0.elapsed().as_secs_f64() * 1000.0;
    let x = gaussian(1);
    let mut cond = vec![0.0f32; COND * P];
    for i in 0..P { cond[2 * P + i] = 1.0; }
    let w0 = std::time::Instant::now();
    let _ = run_sampler(&mut session, &x, &cond)?;
    let warmup_ms = w0.elapsed().as_secs_f64() * 1000.0;
    Ok(Worker {
        session: Mutex::new(session),
        info: format!(
            "session_ms={:.1} warmup_ms={:.1} model={} backend=htp-v75 steps_max={}",
            session_ms,
            warmup_ms,
            model_path.rsplit('/').next().unwrap_or(model_path),
            STEPS_MAX
        ),
    })
}

fn diffuse_impl(seed: u64, steps: usize, cond: &[f32]) -> Result<Vec<f32>, String> {
    if cond.len() != COND * P {
        return Err(format!("bad cond len {}", cond.len()));
    }
    let worker = match WORKER.get() {
        Some(Ok(w)) => w,
        Some(Err(e)) => return Err(e.clone()),
        None => return Err("worker not initialized".to_string()),
    };
    let mut session = worker
        .session
        .lock()
        .map_err(|_| "session mutex poisoned".to_string())?;
    if steps != 16 {
        return Err(format!("fused sampler graph is fixed at 16 Heun steps, got {steps}"));
    }
    let x = gaussian(seed);
    // 16 步 Heun 已经展开进 diff_terrain.onnx，一次 session.run 完成整个采样。
    run_sampler(&mut session, &x, cond)
}

fn get_str(env: &mut JNIEnv, j: &JString) -> String {
    env.get_string(j).map(|s| s.into()).unwrap_or_default()
}

fn jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|j| j.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_dsh_npud_NativeDiffusion_init(
    mut env: JNIEnv,
    _class: JClass,
    lib_dir: JString,
    model_path: JString,
) -> jstring {
    let lib_dir = get_str(&mut env, &lib_dir);
    let model_path = get_str(&mut env, &model_path);
    let msg = match WORKER.get_or_init(|| init_impl(&lib_dir, &model_path)) {
        Ok(w) => format!("OK {}", w.info),
        Err(e) => format!("ERR {e}"),
    };
    jstr(&mut env, &msg)
}

#[no_mangle]
pub extern "system" fn Java_com_dsh_npud_NativeDiffusion_diffuse(
    mut env: JNIEnv,
    _class: JClass,
    seed: jlong,
    steps: jint,
    cond: JFloatArray,
) -> jfloatArray {
    let steps = steps.clamp(4, STEPS_MAX) as usize;
    let cond_vec = match (|| -> Result<Vec<f32>, jni::errors::Error> {
        let n = env.get_array_length(&cond)? as usize;
        let mut v = vec![0.0f32; n];
        env.get_float_array_region(&cond, 0, &mut v)?;
        Ok(v)
    })() {
        Ok(v) => v,
        Err(e) => {
            let _ = env.throw_new("java/lang/RuntimeException", format!("read cond: {e}"));
            return std::ptr::null_mut();
        }
    };
    let result = std::panic::catch_unwind(|| diffuse_impl(seed as u64, steps, &cond_vec));
    match result {
        Ok(Ok(x)) => {
            let arr = match env.new_float_array(x.len() as i32) {
                Ok(a) => a,
                Err(e) => {
                    let _ = env.throw_new("java/lang/RuntimeException", format!("new_float_array: {e}"));
                    return std::ptr::null_mut();
                }
            };
            if let Err(e) = env.set_float_array_region(&arr, 0, &x) {
                let _ = env.throw_new("java/lang/RuntimeException", format!("set_float_array: {e}"));
                return std::ptr::null_mut();
            }
            arr.into_raw()
        }
        Ok(Err(e)) => {
            let _ = env.throw_new("java/lang/RuntimeException", e);
            std::ptr::null_mut()
        }
        Err(_) => {
            let _ = env.throw_new("java/lang/RuntimeException", "worker panic");
            std::ptr::null_mut()
        }
    }
}
