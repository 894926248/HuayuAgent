#[cfg(any(test, target_os = "android"))]
mod protocol;
#[cfg(target_os = "android")]
mod vsock;

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "C" fn AVmPayload_main() -> i32 {
    match vsock::serve() {
        Ok(()) => 0,
        Err(_) => 1,
    }
}
