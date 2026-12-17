package dev.binh.xboxps3bridge;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single persistent `su` root shell so periodic polling never forks `su`
 * repeatedly or spams Magisk toast notifications.
 */
public final class SuShell {
    public static final class Result {
        public final boolean ok;
        public final int exitCode;
        public final String output;

        public Result(boolean ok, int exitCode, String output) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private final AtomicInteger seq = new AtomicInteger(1);
    private Process proc;
    private BufferedWriter in;
    private BufferedReader out;
    private boolean attempted = false;
    private boolean rootGranted = false;

    public synchronized boolean isRootGranted() {
        return rootGranted && proc != null && proc.isAlive();
    }

    public synchronized boolean connect(boolean forceRetry) {
        if (proc != null && proc.isAlive() && rootGranted) return true;
        if (attempted && !forceRetry && !rootGranted) return false;
        closeLocked();
        attempted = true;
        try {
            ProcessBuilder pb = new ProcessBuilder("su");
            pb.redirectErrorStream(true);
            proc = pb.start();
            in = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
            out = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            Result r = runRawLocked("id -u");
            rootGranted = r.ok && r.output.trim().equals("0");
            if (!rootGranted) closeLocked();
            return rootGranted;
        } catch (Throwable t) {
            closeLocked();
            rootGranted = false;
            return false;
        }
    }

    public synchronized Result exec(String cmd) {
        if (!connect(false)) {
            return new Result(false, -1, "ROOT_DENIED");
        }
        return runRawLocked(cmd);
    }

    private Result runRawLocked(String cmd) {
        String marker = "__X360W_END_" + seq.getAndIncrement() + "_";
        try {
            in.write(cmd);
            in.write("\necho ");
            in.write(marker);
            in.write("$?__\n");
            in.flush();

            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = out.readLine()) != null) {
                if (line.startsWith(marker) && line.endsWith("__")) {
                    String codeStr = line.substring(marker.length(), line.length() - 2);
                    int code = 0;
                    try { code = Integer.parseInt(codeStr); } catch (NumberFormatException ignored) {}
                    return new Result(code == 0, code, sb.toString());
                }
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            closeLocked();
            rootGranted = false;
            return new Result(false, -1, "EOF");
        } catch (IOException e) {
            closeLocked();
            rootGranted = false;
            return new Result(false, -1, e.getMessage() == null ? "IO" : e.getMessage());
        }
    }

    public synchronized void close() {
        closeLocked();
    }

    private void closeLocked() {
        try { if (in != null) in.close(); } catch (IOException ignored) {}
        try { if (out != null) out.close(); } catch (IOException ignored) {}
        if (proc != null) {
            try { proc.destroy(); } catch (Throwable ignored) {}
        }
        in = null;
        out = null;
        proc = null;
    }
}
