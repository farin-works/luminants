//! Own the whole launched Minecraft tree, including optional launch wrappers.
//! A child handle alone cannot stop the Java grandchildren of prime-run or
//! gamescope, and dropping a Tokio child does not survive a launcher crash.

use std::io;

pub(crate) struct GameProcessGuard {
    #[cfg(unix)]
    group: i32,
    #[cfg(unix)]
    watcher: std::os::unix::net::UnixStream,
    #[cfg(windows)]
    job: std::os::windows::io::OwnedHandle,
}

impl GameProcessGuard {
    pub(crate) fn attach(child: &mut tokio::process::Child) -> io::Result<Self> {
        #[cfg(unix)]
        {
            use std::os::fd::OwnedFd;
            use std::os::unix::net::UnixStream;
            use std::os::unix::process::CommandExt;

            let group = child
                .id()
                .ok_or_else(|| io::Error::other("Missing game process ID"))?
                as i32;
            // The group was created by CommandExt::process_group(0) before spawn.
            // The second process watches an anonymous pipe; EOF is delivered
            // even if this launcher is SIGKILLed or crashes without cleanup.
            let result = (|| {
                let (reader, watcher) = UnixStream::pair()?;
                let mut command = std::process::Command::new(watchdog_executable()?);
                command
                    .arg("--luminants-internal-game-watchdog")
                    .arg(group.to_string())
                    .stdin(std::process::Stdio::from(OwnedFd::from(reader)))
                    .stdout(std::process::Stdio::null())
                    .stderr(std::process::Stdio::null());
                // An interactive Ctrl-C targets the launcher's foreground
                // process group. Keep the watchdog outside that group so it
                // survives long enough to observe EOF and stop Minecraft.
                command.process_group(0);
                let mut watchdog = command.spawn()?;
                // Reap the helper without blocking the native event loop.
                std::thread::spawn(move || {
                    let _ = watchdog.wait();
                });
                Ok(Self { group, watcher })
            })();
            if result.is_err() {
                // Never leave an unsupervised Java tree running after a
                // failure to create the pipe, locate the helper, or spawn it.
                terminate_group(group, libc::SIGKILL);
                let _ = child.start_kill();
            }
            result
        }
        #[cfg(windows)]
        {
            use std::os::windows::io::{FromRawHandle, OwnedHandle};
            use windows_sys::Win32::System::JobObjects::{
                AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
                SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
                JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
            };

            // The job handle is not inheritable. Windows closes it even when
            // the launcher crashes, killing every process assigned to the job.
            let raw = unsafe { CreateJobObjectW(std::ptr::null(), std::ptr::null()) };
            if raw.is_null() {
                let _ = child.start_kill();
                return Err(io::Error::last_os_error());
            }
            let job = unsafe { OwnedHandle::from_raw_handle(raw) };
            let mut limits = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            let initialized = unsafe {
                SetInformationJobObject(
                    raw,
                    JobObjectExtendedLimitInformation,
                    &limits as *const _ as *const _,
                    std::mem::size_of_val(&limits) as u32,
                )
            };
            let Some(process) = child.raw_handle() else {
                let _ = child.start_kill();
                return Err(io::Error::other("Missing game handle"));
            };
            if initialized == 0 || unsafe { AssignProcessToJobObject(raw, process) } == 0 {
                let error = io::Error::last_os_error();
                let _ = child.start_kill();
                return Err(error);
            }
            Ok(Self { job })
        }
    }

    /// Immediate cleanup for an OS exit event or a timed-out graceful stop.
    pub(crate) fn terminate(&self) {
        #[cfg(unix)]
        terminate_group(self.group, libc::SIGKILL);
        #[cfg(windows)]
        {
            use std::os::windows::io::AsRawHandle;
            use windows_sys::Win32::System::JobObjects::TerminateJobObject;
            unsafe {
                TerminateJobObject(self.job.as_raw_handle(), 1);
            }
        }
    }
}

/// The watchdog must run the same executable image as its parent. On Linux a
/// build/update can replace the path of the running launcher, making
/// current_exe() end in " (deleted)" or point to a different binary. procfs
/// follows the still-open executable inode, without weakening supervision.
#[cfg(unix)]
fn watchdog_executable() -> io::Result<std::path::PathBuf> {
    #[cfg(target_os = "linux")]
    {
        Ok(std::path::PathBuf::from(format!(
            "/proc/{}/exe",
            std::process::id()
        )))
    }
    #[cfg(not(target_os = "linux"))]
    {
        std::env::current_exe()
    }
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;

    #[test]
    fn watchdog_can_execute_after_launcher_path_is_unlinked() {
        const CHILD: &str = "LUMINANTS_TEST_UNLINKED_WATCHDOG";
        if let Some(path) = std::env::var_os(CHILD) {
            std::fs::remove_file(path).unwrap();
            let status = std::process::Command::new(watchdog_executable().unwrap())
                .arg("--list")
                .stdout(std::process::Stdio::null())
                .status()
                .unwrap();
            assert!(status.success());
            return;
        }
        let directory = tempfile::tempdir().unwrap();
        let copy = directory.path().join("launcher-test");
        std::fs::copy(std::env::current_exe().unwrap(), &copy).unwrap();
        let output = std::process::Command::new(&copy)
            .args([
                "--exact",
                "game_process::tests::watchdog_can_execute_after_launcher_path_is_unlinked",
            ])
            .env(CHILD, &copy)
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stdout)
        );
        assert!(!copy.exists(), "child did not run the regression test");
    }
}

impl Drop for GameProcessGuard {
    fn drop(&mut self) {
        self.terminate();
        #[cfg(unix)]
        {
            use std::io::Write;
            // Tell the watchdog this was intentional cleanup. Its EOF path is
            // reserved for an unclean launcher termination.
            let _ = self.watcher.write_all(b"D");
        }
        // Windows closes the OwnedHandle here, also terminating any surviving
        // job member after the direct process has exited.
    }
}

#[cfg(unix)]
fn terminate_group(group: i32, signal: i32) {
    if group > 1 {
        unsafe {
            libc::kill(-group, signal);
        }
    }
}

#[cfg(unix)]
pub(crate) fn run_watchdog(group: i32) {
    use std::io::Read;
    // This helper has no access to credentials and never starts Tauri.
    // Its only input is one inherited anonymous pipe from its parent.
    let mut flag = [0u8; 1];
    match std::io::stdin().read_exact(&mut flag) {
        Ok(()) if flag == *b"D" => {}
        _ => {
            terminate_group(group, libc::SIGTERM);
            std::thread::sleep(std::time::Duration::from_secs(3));
            terminate_group(group, libc::SIGKILL);
        }
    }
}
