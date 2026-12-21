//! One-shot child -> launcher status pipe. Only the first app_process child writes.
//! A PID followed by close-on-exec EOF acknowledges exec, not Binder readiness.
use std::fs::File;
use std::io::{self, Read};
use std::os::fd::{AsRawFd, FromRawFd};
use std::time::{Duration, Instant};

pub(crate) fn channel() -> io::Result<(File, File)> {
    let mut fds = [-1; 2];
    // SAFETY: pipe2 initializes both slots on success. Each descriptor is owned exactly once.
    if unsafe { libc::pipe2(fds.as_mut_ptr(), libc::O_CLOEXEC) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let pair = unsafe { (File::from_raw_fd(fds[0]), File::from_raw_fd(fds[1])) };
    if fds[0] <= libc::STDERR_FILENO {
        return Err(io::Error::other(
            "startup pipe overlaps standard descriptors",
        ));
    }
    Ok(pair)
}

pub(crate) fn await_exec(mut reader: File, timeout: Duration) -> io::Result<libc::pid_t> {
    let deadline = Instant::now() + timeout;
    let mut frame = [0; size_of::<libc::pid_t>() + 1];
    let mut used = 0;
    let mut pfd = libc::pollfd {
        fd: reader.as_raw_fd(),
        events: libc::POLLIN,
        revents: 0,
    };
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        let ms = remaining.as_millis().min(i32::MAX as u128) as i32;
        // SAFETY: pfd describes the live, exclusively owned pipe reader.
        let ready = unsafe { libc::poll(&raw mut pfd, 1, ms) };
        if ready == 0 {
            return Err(io::ErrorKind::TimedOut.into());
        }
        let read = if ready < 0 {
            Err(io::Error::last_os_error())
        } else {
            reader.read(&mut frame[used..])
        };
        match read {
            Err(e) if e.kind() == io::ErrorKind::Interrupted && !remaining.is_zero() => continue,
            Err(e) => return Err(e),
            Ok(0) => break,
            Ok(n) => used += n,
        }
        if used == frame.len() {
            return Err(io::Error::other("app_process exec failed"));
        }
    }
    let bytes = frame[..used]
        .try_into()
        .map_err(|_| io::ErrorKind::UnexpectedEof)?;
    let pid = libc::pid_t::from_ne_bytes(bytes);
    if pid <= 1 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(pid)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn receive(data: &[u8]) -> io::Result<libc::pid_t> {
        let (reader, mut writer) = channel()?;
        writer.write_all(data)?;
        drop(writer);
        await_exec(reader, Duration::from_secs(1))
    }

    #[test]
    fn accepts_only_complete_positive_pid_followed_by_eof() {
        assert_eq!(receive(&4242_i32.to_ne_bytes()).unwrap(), 4242);
        for pid in [-1_i32, 0, 1] {
            assert!(receive(&pid.to_ne_bytes()).is_err());
        }
        for length in 0..4 {
            assert!(receive(&[1; 4][..length]).is_err());
        }
        assert!(receive(&[1; 5]).is_err());
    }

    #[test]
    fn pid_alone_is_not_exec_confirmation() {
        let (reader, mut writer) = channel().unwrap();
        writer.write_all(&4242_i32.to_ne_bytes()).unwrap();
        let err = await_exec(reader, Duration::from_millis(5)).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::TimedOut);
    }
}
