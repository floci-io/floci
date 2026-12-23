package io.floci.aws.services.mwaa;

/**
 * How the Airflow container's log says where each of its lines is from, for {@link MwaaLogShipper}: the bootstrap
 * script writes these marks, so that one log carries every component's output and the log files Airflow writes.
 */
final class MwaaLogOutput {

    /** Starts a line that names what the unmarked lines after it are from, one of the steps below. */
    static final String STEP_MARK = "[floci-step] ";
    static final String STARTUP_SCRIPT = "startup-script";
    static final String REQUIREMENTS = "requirements";
    static final String BOOTSTRAP = "bootstrap";
    static final String WEB_SERVER = "webserver";
    /** Holds the step the script is at, for a Floci that takes the container over. */
    static final String STEP_PATH = "/tmp/floci-step";

    static final String SCHEDULER_MARK = "[scheduler] ";
    static final String TRIGGERER_MARK = "[triggerer] ";
    static final String DAG_PROCESSOR_MARK = "[dag-processor] ";

    /** Starts a line that holds an event of one of Airflow's log files, in JSON. */
    static final String FILE_MARK = "[log-file] ";

    /**
     * Writes what is new in Airflow's log files to the container's log: each task attempt's own, and those of DAG
     * processing. A line that does not start as Airflow starts one belongs to the event before it. How far each file
     * was read is kept beside them, on the volume that outlives the container, so nothing is sent twice when the
     * environment comes back; the files of an environment from before this existed count as read.
     *
     * <p>The names of the DAG processing streams are the ones Amazon MWAA's images give them. A long message takes
     * several lines, all but its last marked {@code more}: Docker cuts a line at 16 KB, and a character is at most 12
     * bytes of JSON. Looking through the files takes a twentieth of the time at most, however many there are.
     */
    private static final String FILE_READER = """
            import json, os, re, sys, time
            logs, state = sys.argv[1], os.path.join(sys.argv[1], ".floci-log-offsets")

            def stream_of(path):
                folder, name = path.split("/", 1)[0], os.path.basename(path)
                if folder == "scheduler":
                    return False, "scheduler_" + name
                if folder == "dag_processor":
                    return False, "scheduler_dag_processor_" + name
                if folder == "dag_processor_manager":
                    return False, name
                return True, re.sub("[:*]", "_", path)

            def send(path, message):
                task, stream = stream_of(path)
                for start in range(0, len(message), 1000):
                    print("%s" + json.dumps({"task": task, "stream": stream, "first": start == 0,
                                             "more": start + 1000 < len(message),
                                             "message": message[start:start + 1000]}), flush=True)

            def files():
                for folder, _, names in os.walk(logs):
                    for name in sorted(names):
                        if name.endswith(".log"):
                            path = os.path.join(folder, name)
                            try:
                                yield os.path.relpath(path, logs), path, os.stat(path).st_size
                            except FileNotFoundError:
                                pass

            def read(relative, path, offset):
                with open(path, "rb") as source:
                    begins = b"{" if source.read(1) == b"{" else b"["
                    source.seek(offset)
                    # The rest of a line still being written is for the next pass, one longer than a read is not cut.
                    chunk = source.read(1 << 20)
                    if chunk and b"\\n" not in chunk:
                        chunk += source.readline()
                end = chunk.rfind(b"\\n") + 1
                event = []
                for line in chunk[:end].splitlines():
                    if event and line.startswith(begins):
                        send(relative, b"\\n".join(event).decode(errors="replace"))
                        event = []
                    event.append(line)
                if event:
                    send(relative, b"\\n".join(event).decode(errors="replace"))
                return offset + end

            def save(offsets):
                with open(state + ".new", "w") as saved:
                    json.dump(offsets, saved)
                os.replace(state + ".new", state)

            try:
                with open(state) as saved:
                    offsets = json.load(saved)
            except (OSError, ValueError):
                offsets = {relative: size for relative, _, size in files()}
                save(offsets)
            while True:
                started = time.monotonic()
                seen = {}
                for relative, path, size in files():
                    offset = offsets.get(relative, 0)
                    # A file that shrank was started again.
                    offset = 0 if size < offset else offset
                    try:
                        seen[relative] = read(relative, path, offset) if size > offset else offset
                    except FileNotFoundError:
                        pass
                if seen != offsets:
                    offsets = seen
                    save(offsets)
                time.sleep(max(1, 20 * (time.monotonic() - started)))
            """.formatted(FILE_MARK);

    private MwaaLogOutput() {
    }

    /** Says what the script's own output is from here on. */
    static String step(String name) {
        return "echo " + name + " > " + STEP_PATH + "; echo '" + STEP_MARK + name + "'\n";
    }

    /** Runs {@link #FILE_READER} on Airflow's log folder beside the components, again if it exits. */
    static String readFilesInBackground(String logsFolder) {
        return "(while true; do python3 -c '" + FILE_READER + "' " + logsFolder + "; sleep 5; done) & ";
    }

    /**
     * Runs {@code command} in the background with each line of its output marked. The mark is added by a reader of a
     * named pipe that it holds open itself, so the command can end, leaving processes that still write, and start
     * again without either waiting for the other.
     */
    static String markedInBackground(String component, String mark, String command) {
        String pipe = "/tmp/floci-" + component + ".pipe";
        return "[ -p " + pipe + " ] || mkfifo " + pipe + "; "
                + "(while true; do sed -u 's/^/" + mark + "/' <>" + pipe
                + "; done) & "
                + command + " >" + pipe + " 2>&1 & ";
    }
}
