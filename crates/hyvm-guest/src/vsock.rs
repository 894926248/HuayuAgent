use crate::protocol::Server;
use libc::{AF_VSOCK, SOCK_STREAM, VMADDR_CID_ANY, VMADDR_CID_HOST, sockaddr_vm};
use std::{
    io,
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    os::unix::net::UnixStream,
    sync::Arc,
    thread,
};

const PORT: u32 = 5678;

pub fn serve() -> io::Result<()> {
    // SAFETY: successful descriptors are transferred exactly once to their owners.
    let fd = unsafe { libc::socket(AF_VSOCK, SOCK_STREAM | libc::SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    let addr = sockaddr_vm {
        svm_family: AF_VSOCK as _,
        svm_reserved1: 0,
        svm_port: PORT,
        svm_cid: VMADDR_CID_ANY,
        svm_zero: [0; 4],
    };
    // SAFETY: sockaddr_vm and its length match the socket family.
    if unsafe {
        libc::bind(
            fd.as_raw_fd(),
            (&raw const addr).cast(),
            size_of::<sockaddr_vm>() as _,
        )
    } < 0
        || unsafe { libc::listen(fd.as_raw_fd(), libc::SOMAXCONN) } < 0
    {
        return Err(io::Error::last_os_error());
    }
    notify_payload_ready();
    let registry = Arc::new(Server::default());
    loop {
        let mut peer = addr;
        let mut len = size_of::<sockaddr_vm>() as libc::socklen_t;
        // SAFETY: peer and len remain writable through accept4.
        let client = unsafe {
            libc::accept4(
                fd.as_raw_fd(),
                (&raw mut peer).cast(),
                &mut len,
                libc::SOCK_CLOEXEC,
            )
        };
        if client < 0 {
            let error = io::Error::last_os_error();
            if matches!(
                error.kind(),
                io::ErrorKind::Interrupted | io::ErrorKind::ConnectionAborted
            ) {
                continue;
            }
            return Err(error);
        }
        let stream = unsafe { UnixStream::from_raw_fd(client) };
        if peer.svm_cid != VMADDR_CID_HOST {
            continue;
        }
        let server = registry.clone();
        // A separate connection must be able to cancel an in-flight exec.
        let worker = thread::Builder::new().spawn(move || {
            let disconnected = || {
                let mut poll = libc::pollfd {
                    fd: stream.as_raw_fd(),
                    events: libc::POLLRDHUP,
                    revents: 0,
                };
                // SAFETY: a single live pollfd, zero wait.
                let result = unsafe { libc::poll(&mut poll, 1, 0) };
                result != 0
            };
            if server.handle(&stream, &stream, disconnected).is_err() {
                // Reject invalid frames / peer loss by closing just this connection.
                drop(stream);
            }
        });
        if let Err(error) = worker {
            // EAGAIN drops this client with the closure; preserve the listener for later clients.
            if error.kind() != io::ErrorKind::WouldBlock {
                return Err(error);
            }
        }
    }
}

pub(crate) fn payload_symbol(name: &std::ffi::CStr) -> *mut libc::c_void {
    // SAFETY: names are NUL terminated. Keep the payload library loaded for the VM lifetime.
    unsafe {
        let mut symbol = libc::dlsym(libc::RTLD_DEFAULT, name.as_ptr());
        if symbol.is_null() {
            let library = libc::dlopen(c"libvm_payload.so".as_ptr(), libc::RTLD_NOW);
            if !library.is_null() {
                symbol = libc::dlsym(library, name.as_ptr());
            }
        }
        symbol
    }
}

fn notify_payload_ready() {
    let symbol = payload_symbol(c"AVmPayload_notifyPayloadReady");
    if !symbol.is_null() {
        // SAFETY: Microdroid exports this function with the void(void) ABI.
        unsafe {
            let notify: unsafe extern "C" fn() = std::mem::transmute(symbol);
            notify();
        }
    }
}
