use crate::pair_reader;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JByteArray, JObject, JValue};
use jni::{EnvUnowned, jni_sig, jni_str};

// PairingSocket owns the Wi-Fi socket. No native state or handles survive this call.
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_synanc_reader_PairingSocket_pair(
    mut env: EnvUnowned,
    socket: JObject,
    code: JByteArray,
) -> jni::sys::jbyteArray {
    env.with_env(|env| -> jni::errors::Result<_> {
        let digits = env.convert_byte_array(code)?;
        let Ok(credential) = pair_reader(&digits, |request, size| {
            let bytes = env.byte_array_from_slice(request)?;
            let response = env
                .call_method(
                    &socket,
                    jni_str!("exchange"),
                    jni_sig!("([BI)[B"),
                    &[JValue::Object(&bytes), JValue::Int(size.try_into()?)],
                )?
                .l()?;
            let array = JByteArray::cast_local(env, response)?;
            Ok(env.convert_byte_array(array)?)
        }) else {
            return Ok(std::ptr::null_mut());
        };
        Ok(env.byte_array_from_slice(&credential)?.into_raw())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
