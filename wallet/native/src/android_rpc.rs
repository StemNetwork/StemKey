use std::sync::OnceLock;

use anyhow::{Context, Result};
use jni::{
    JNIEnv, JavaVM,
    objects::{JObject, JString, JValue},
};
use serde_json::Value;

static VM: OnceLock<JavaVM> = OnceLock::new();

pub(crate) fn initialize(env: &JNIEnv) -> Result<()> {
    if VM.get().is_none() {
        let _ = VM.set(env.get_java_vm()?);
    }
    Ok(())
}

pub(crate) fn exchange(endpoint: &str, kind: u32, packet: &[u8]) -> Result<Value> {
    let mut env = VM.get().context("Android wallet transport is unavailable")?.get_env()?;
    let reply = env.with_local_frame(8, |env| -> Result<String> {
        let url = JObject::from(env.new_string(endpoint)?);
        let data = JObject::from(env.byte_array_from_slice(packet)?);
        let result = env.call_static_method(
            "org/stem/wallet/StemHttpsRpc",
            "exchange",
            "(Ljava/lang/String;I[B)Ljava/lang/String;",
            &[JValue::Object(&url), JValue::Int(i32::try_from(kind)?), JValue::Object(&data)],
        )?.l()?;
        let result = JString::from(result);
        Ok(env.get_string(&result)?.into())
    })?;
    serde_json::from_str(&reply).context("Invalid Stem HTTPS reply")
}
