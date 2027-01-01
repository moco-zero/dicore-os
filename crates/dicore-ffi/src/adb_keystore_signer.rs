//! 跨 JNI 桥接 AndroidKeyStore RSA 硬件密钥库的 [`AdbTokenSigner`] 实现。
//!
//! 解决 `ro.adb.secure=1` 生产车机上本机 `127.0.0.1:5555` `adbd` 下发 `CMD_AUTH(AUTH_TYPE_TOKEN)` 时，
//! 纯 Rust 协议栈委托宿主 `AndroidKeyStore` (`NONEwithRSA`) 完成 35 字节 ASN.1 SHA-1 DigestInfo 私钥签名，
//! 并在用户交互授权态下按需上报 524 字节 Android `RSAPublicKey` 结构请求一次性信任注册。

use std::cell::RefCell;

use dicore_adb::AdbTokenSigner;
use dicore_protocol::DiCoreError;
use jni::objects::{JByteArray, JObject, JValue};
use jni::sys::{JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

/// 绑定当前 JNI 调用栈 `AdbChallengeSigner` 实例的本机 ADB 挑战签名器。
pub struct JniKeyStoreAdbSigner<'local, 'env> {
    env: RefCell<&'env mut JNIEnv<'local>>,
    signer_obj: &'env JObject<'local>,
    allow_enroll: bool,
}

impl<'local, 'env> JniKeyStoreAdbSigner<'local, 'env> {
    /// 创建委托 JVM `cc.dicore.caros.adb.AdbChallengeSigner` 签名实例的适配器。
    pub fn new(
        env: &'env mut JNIEnv<'local>,
        signer_obj: &'env JObject<'local>,
        allow_enroll: bool,
    ) -> Self {
        Self {
            env: RefCell::new(env),
            signer_obj,
            allow_enroll,
        }
    }

    fn clear_pending_jni_exception(env: &mut JNIEnv<'local>) {
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
    }
}

impl AdbTokenSigner for JniKeyStoreAdbSigner<'_, '_> {
    fn sign_digest_info(&self, digest_info: &[u8; 35]) -> Result<Vec<u8>, DiCoreError> {
        if self.signer_obj.is_null() {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: "local_adb".to_string(),
                required_domain: "adb.keystore_identity".to_string(),
            });
        }

        let mut env = self
            .env
            .try_borrow_mut()
            .map_err(|_| DiCoreError::IoFailure {
                reason: "JNIEnv 可变借用冲突".to_string(),
            })?;

        let Ok(j_digest) = env.byte_array_from_slice(digest_info) else {
            Self::clear_pending_jni_exception(&mut env);
            return Err(DiCoreError::IoFailure {
                reason: "分配 ADB DigestInfo JNI 字节数组失败".to_string(),
            });
        };
        let arg_obj = JObject::from(j_digest);
        let auto_create = if self.allow_enroll {
            JNI_TRUE
        } else {
            JNI_FALSE
        };
        // 仅在交互配对入口 (allow_enroll == true) 允许 KeyStore 按需生成新密钥；后台静默调用严禁自动建钥
        let call_res = env.call_method(
            self.signer_obj,
            "signDigestInfo",
            "([BZ)[B",
            &[JValue::Object(&arg_obj), JValue::Bool(auto_create)],
        );

        let Ok(ret_val) = call_res else {
            Self::clear_pending_jni_exception(&mut env);
            return Err(DiCoreError::PermissionDenied {
                plugin_id: "local_adb".to_string(),
                required_domain: "adb.keystore_sign_failed".to_string(),
            });
        };
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return Err(DiCoreError::PermissionDenied {
                plugin_id: "local_adb".to_string(),
                required_domain: "adb.keystore_sign_exception".to_string(),
            });
        }

        let Ok(ret_obj) = ret_val.l() else {
            return Err(DiCoreError::InvalidPayload {
                reason: "ADB 签名返回值类型错误".to_string(),
            });
        };
        if ret_obj.is_null() {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: "local_adb".to_string(),
                required_domain: "adb.keystore_identity".to_string(),
            });
        }

        let j_sig = JByteArray::from(ret_obj);
        let Ok(sig_bytes) = env.convert_byte_array(&j_sig) else {
            Self::clear_pending_jni_exception(&mut env);
            return Err(DiCoreError::IoFailure {
                reason: "读取 AndroidKeyStore RSA 签名字节失败".to_string(),
            });
        };
        if sig_bytes.is_empty() {
            return Err(DiCoreError::PermissionDenied {
                plugin_id: "local_adb".to_string(),
                required_domain: "adb.keystore_empty_signature".to_string(),
            });
        }
        Ok(sig_bytes)
    }

    fn enroll_public_key(&self) -> Option<Vec<u8>> {
        if !self.allow_enroll || self.signer_obj.is_null() {
            return None;
        }
        let Ok(mut env) = self.env.try_borrow_mut() else {
            return None;
        };
        let call_res = env.call_method(self.signer_obj, "getEnrollPublicKey", "()[B", &[]);
        let Ok(ret_val) = call_res else {
            Self::clear_pending_jni_exception(&mut env);
            return None;
        };
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return None;
        }
        let ret_obj = ret_val.l().ok()?;
        if ret_obj.is_null() {
            return None;
        }
        let j_pub = JByteArray::from(ret_obj);
        match env.convert_byte_array(&j_pub) {
            Ok(bytes) if !bytes.is_empty() => Some(bytes),
            _ => {
                Self::clear_pending_jni_exception(&mut env);
                None
            }
        }
    }
}
