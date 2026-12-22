//! One control channel per server generation. Only the manager receives the client ends
//! through an authenticated Binder transaction. No listener, address, or command parser.
use crate::startup;
use std::fs::File;
use std::io::{self, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd};
use std::time::Duration;

pub(crate) const RESTART: i32 = 76;
const PARK_15M: i32 = 77;
const PARK_1H: i32 = 78;
const PARK_6H: i32 = 79;
const PARK_SESSION: i32 = 80;

pub(crate) fn timeout(code: i32) -> Option<Option<Duration>> {
    let seconds = match code {
        RESTART => 15,
        PARK_15M => 900,
        PARK_1H => 3600,
        PARK_6H => 21600,
        PARK_SESSION => return Some(None),
        _ => return None,
    };
    Some(Some(Duration::from_secs(seconds)))
}

pub(crate) struct Supervisor {
    commands: File,
    events: File,
}

pub(crate) struct Client {
    commands: File,
    events: File,
}

pub(crate) fn channel() -> io::Result<(Supervisor, Client)> {
    let (commands, tx) = startup::channel()?;
    let (rx, events) = startup::channel()?;
    Ok((
        Supervisor { commands, events },
        Client {
            commands: tx,
            events: rx,
        },
    ))
}

impl Client {
    /// Called only between fork and exec in the single-threaded child.
    pub(crate) fn inherit(&self) -> io::Result<()> {
        let command = self.commands.as_raw_fd();
        let event = self.events.as_raw_fd();
        for fd in [command, event] {
            // SAFETY: both descriptors are live, private pipe ends.
            if unsafe { libc::fcntl(fd, libc::F_SETFD, 0) } == -1 {
                return Err(io::Error::last_os_error());
            }
        }
        // SAFETY: this process has no other threads. app_process consumes the FDs at entry.
        unsafe { std::env::set_var("NIGHTZUKU_SESSION_FDS", format!("{command},{event}")) };
        Ok(())
    }
}

// BOOTTIME includes deep sleep. This timer won't wake the device.
fn deadline(duration: Duration) -> io::Result<File> {
    // SAFETY: the kernel returns an owned descriptor or -1.
    let fd = unsafe { libc::timerfd_create(libc::CLOCK_BOOTTIME, libc::TFD_CLOEXEC) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: take the fresh descriptor exactly once.
    let timer = unsafe { File::from_raw_fd(fd) };
    let spec = libc::itimerspec {
        it_interval: libc::timespec {
            tv_sec: 0,
            tv_nsec: 0,
        },
        it_value: libc::timespec {
            tv_sec: duration.as_secs() as _,
            tv_nsec: duration.subsec_nanos() as _,
        },
    };
    // SAFETY: spec is initialized and the previous value is not needed.
    if unsafe { libc::timerfd_settime(fd, 0, &spec, std::ptr::null_mut()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(timer)
}

impl Supervisor {
    /// Only reached after waitpid confirms a planned exit. EOF always revokes the lease.
    pub(crate) fn wait(mut self, duration: Option<Duration>) -> io::Result<bool> {
        let timer = duration.map(deadline).transpose()?;
        let mut fds = [
            libc::pollfd {
                fd: self.commands.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            },
            libc::pollfd {
                fd: timer.as_ref().map_or(-1, AsRawFd::as_raw_fd),
                events: libc::POLLIN,
                revents: 0,
            },
        ];
        self.events.write_all(b"P")?;
        loop {
            // SAFETY: both files are owned here for the entire poll.
            if unsafe { libc::poll(fds.as_mut_ptr(), 2, -1) } < 0 {
                let err = io::Error::last_os_error();
                if err.kind() == io::ErrorKind::Interrupted {
                    continue;
                }
                return Err(err);
            }
            if fds[1].revents != 0 || fds[0].revents & libc::POLLIN == 0 {
                return Ok(false);
            }
            let mut command = [0];
            self.commands.read_exact(&mut command)?;
            if command != *b"R" {
                return Ok(false);
            }
            self.events.write_all(b"R")?;
            return Ok(true);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_explicit_exit_codes_are_planned() {
        for code in 0..=255 {
            assert_eq!(timeout(code).is_some(), (76..=80).contains(&code));
        }
        assert_eq!(timeout(RESTART), Some(Some(Duration::from_secs(15))));
        assert_eq!(timeout(PARK_15M), Some(Some(Duration::from_secs(900))));
        assert_eq!(timeout(PARK_1H), Some(Some(Duration::from_secs(3600))));
        assert_eq!(timeout(PARK_6H), Some(Some(Duration::from_secs(21600))));
        assert_eq!(timeout(PARK_SESSION), Some(None));
    }

    #[test]
    fn acknowledgement_precedes_one_shot_resume() {
        let (parent, mut client) = channel().unwrap();
        let join = std::thread::spawn(move || parent.wait(Some(Duration::from_secs(1))));
        let mut event = [0];
        client.events.read_exact(&mut event).unwrap();
        assert_eq!(&event, b"P");
        client.commands.write_all(b"R").unwrap();
        client.events.read_exact(&mut event).unwrap();
        assert_eq!(&event, b"R");
        assert!(join.join().unwrap().unwrap());
        assert_eq!(client.events.read(&mut event).unwrap(), 0);
    }

    #[test]
    fn end_and_invalid_frames_never_restart() {
        for msg in [b'E', 0, b'p', 255] {
            let (parent, mut client) = channel().unwrap();
            client.commands.write_all(&[msg]).unwrap();
            assert!(!parent.wait(None).unwrap());
        }
    }

    #[test]
    fn losing_the_manager_revokes_an_unbounded_session() {
        let (parent, client) = channel().unwrap();
        drop(client.commands);
        assert!(!parent.wait(None).unwrap());
    }

    #[test]
    fn bounded_wait_expires_without_a_message() {
        let (parent, _client) = channel().unwrap();
        assert!(!parent.wait(Some(Duration::from_millis(5))).unwrap());
    }
}
