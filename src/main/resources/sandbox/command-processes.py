import ctypes
import os
from pathlib import Path
import selectors
import signal
import subprocess
import sys
import time


MARKER = "QGENTS_EXECUTION_ID"
PR_SET_CHILD_SUBREAPER = 36


def cancellation_file(execution):
    return Path("/tmp") / (".qgents-cancel-" + execution)


def launch(command):
    execution = os.environ[MARKER]
    read_status, write_status = os.pipe()
    streams = [(os.pipe(), fd) for fd in (1, 2)]
    if os.fork():
        os.close(write_status)
        with selectors.DefaultSelector() as selector:
            selector.register(read_status, selectors.EVENT_READ, None)
            for (read_fd, write_fd), output in streams:
                os.close(write_fd)
                os.set_blocking(read_fd, False)
                selector.register(read_fd, selectors.EVENT_READ, output)
            # Background children can keep their inherited streams open after the foreground command exits.
            while True:
                for key, _ in selector.select():
                    if key.data is None:
                        status = int(os.read(read_status, 16) or b"125")
                        for stream in list(selector.get_map().values()):
                            if stream.data is not None:
                                forward(selector, stream, drain=True)
                        return status
                    forward(selector, key)

    os.close(read_status)
    for (read_fd, write_fd), output in streams:
        os.close(read_fd)
        os.dup2(write_fd, output)
        os.close(write_fd)
    try:
        os._exit(supervise(execution, command, write_status))
    except OSError as error:
        print(error, file=sys.stderr, flush=True)
        os._exit(125)


def forward(selector, key, drain=False):
    # After the command exits, take a bounded final read from each pipe. The background
    # process may be writing continuously.
    remaining = 1024 * 1024 if drain else 65536
    while remaining:
        try:
            data = os.read(key.fd, min(remaining, 65536))
        except BlockingIOError:
            return
        if not data:
            selector.unregister(key.fd)
            os.close(key.fd)
            return
        remaining -= len(data)
        view = memoryview(data)
        try:
            while view:
                view = view[os.write(key.data, view):]
        except BrokenPipeError:
            pass


def report_status(fd, status):
    try:
        os.write(fd, str(status).encode())
    except BrokenPipeError:
        pass
    finally:
        os.close(fd)


def supervise(execution, command, write_status):
    os.setsid()
    # Adopt double-forked descendants even when they clear their environment or change session.
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
        raise OSError(ctypes.get_errno(), "prctl(PR_SET_CHILD_SUBREAPER)")
    if cancellation_file(execution).exists():
        report_status(write_status, 143)
        return 143
    environment = os.environ.copy()
    del environment[MARKER]
    try:
        command_process = subprocess.Popen(command, env=environment)
    except OSError as error:
        print(error, file=sys.stderr, flush=True)
        report_status(write_status, 127)
        return 127

    # Only the command owns the exec output. The supervisor may live beyond its exit.
    with open(os.devnull, "r+b") as null:
        for fd in (0, 1, 2):
            os.dup2(null.fileno(), fd)
    status = command_process.wait()
    report_status(write_status, status if status >= 0 else 128 - status)
    while True:
        try:
            os.waitpid(-1, 0)
        except ChildProcessError:
            return 0


def process_stat(directory):
    fields = (directory / "stat").read_text(errors="replace").rsplit(")", 1)[1].split()
    return fields[0], int(fields[1]), fields[19]


def snapshot(execution):
    markers = set()
    processes = {}
    prefix = MARKER.encode() + b"="
    marker = prefix if execution is None else prefix + execution.encode()
    for directory in Path("/proc").iterdir():
        if not directory.name.isdigit() or int(directory.name) in (1, os.getpid()):
            continue
        pid = int(directory.name)
        try:
            state, parent, started = process_stat(directory)
            if state in ("Z", "X"):
                continue
            processes[pid] = (parent, started)
            environment = (directory / "environ").read_bytes().split(b"\0")
        except (ProcessLookupError, FileNotFoundError, PermissionError):
            continue
        if any(entry.startswith(marker) if execution is None else entry == marker
               for entry in environment):
            markers.add(pid)
    targets = set(markers)
    while True:
        children = {pid for pid, (parent, _) in processes.items() if parent in targets}
        if children <= targets:
            return markers, {pid: processes[pid][1] for pid in targets - markers}
        targets.update(children)


def stop(execution):
    if execution is not None:
        # Also closes the race with an exec start request which Docker has yet to schedule.
        cancellation_file(execution).touch()
    started = time.monotonic()
    terminated = set()
    empty_scans = 0
    while True:
        markers, processes = snapshot(execution)
        empty_scans = 0 if markers else empty_scans + 1
        if empty_scans == 2:
            return
        elapsed = time.monotonic() - started
        if elapsed >= 4:
            raise TimeoutError("Sandbox command processes did not exit")
        for pid, birth in processes.items():
            sig = signal.SIGKILL if elapsed >= 0.25 else signal.SIGTERM
            if sig == signal.SIGTERM and (pid, birth) in terminated:
                continue
            try:
                fd = os.pidfd_open(pid)
                try:
                    if process_stat(Path("/proc") / str(pid))[2] == birth:
                        signal.pidfd_send_signal(fd, sig)
                        terminated.add((pid, birth))
                finally:
                    os.close(fd)
            except (FileNotFoundError, ProcessLookupError):
                pass
        time.sleep(0.025)


if sys.argv[1] == "launch":
    sys.exit(launch(sys.argv[2:]))
stop(sys.argv[2] if len(sys.argv) > 2 else None)
