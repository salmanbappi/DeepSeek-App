package com.dsh.gateway.handlers;

import android.content.Context;
import android.util.Log;

import com.dsh.BuildConfig;
import com.dsh.log.CommandHistory;
import com.dsh.log.CommandRecord;
import com.dsh.log.LogRingBuffer;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Handles command execution requests with bounded concurrency, output caps, and force termination.
 */
public final class ExecHandler {

    private static final String TAG = "ExecHandler";
    private static final int MAX_CONCURRENT_EXECS = 2;
    private static final int MAX_OUTPUT_CHARS = 256 * 1024;

    private final Context context;
    private final CommandHistory history;
    private final LogRingBuffer logBuffer;
    private final Semaphore execSlots = new Semaphore(MAX_CONCURRENT_EXECS);

    public ExecHandler(Context context, CommandHistory history, LogRingBuffer logBuffer) {
        this.context = context.getApplicationContext();
        this.history = history;
        this.logBuffer = logBuffer;
    }

    public JSONObject handle(JSONObject payload) {
        String cmd = payload.optString("cmd", "").trim();
        String source = payload.optString("source", "agent");
        long timeoutMs = Math.max(100L, Math.min(300000L, payload.optLong("timeout_ms", 30000)));
        boolean useRish = payload.optBoolean("rish", false);
        String cwdPath = payload.optString("cwd", context.getFilesDir().getAbsolutePath());

        String cmdId = "cmd_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 4);
        long startTime = System.currentTimeMillis();

        if (cmd.isEmpty()) {
            return errorResponse("empty command");
        }

        boolean acquired = false;
        try {
            acquired = execSlots.tryAcquire(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        if (!acquired) {
            return errorResponse("exec concurrency limit reached");
        }

        if (BuildConfig.DEBUG) {
            String startMsg = String.format("[EXEC] START [%s] (source=%s): %s", cmdId, source, cmd);
            Log.d(TAG, startMsg);
            if (logBuffer != null) {
                logBuffer.append("exec", "DEBUG", startMsg);
            }
        }

        int exitCode = -1;
        StringBuilder stdoutBuf = new StringBuilder();
        StringBuilder stderrBuf = new StringBuilder();
        String status = "ERROR";
        Process proc = null;

        try {
            ProcessBuilder pb;
            if (useRish) {
                pb = new ProcessBuilder(resolveRishPath(), "-c", cmd);
            } else {
                pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            }

            File cwd = new File(cwdPath);
            if (cwd.isDirectory()) {
                pb.directory(cwd);
            }

            String home = context.getFilesDir().getAbsolutePath();
            String prefix = home + "/usr";
            pb.environment().put("HOME", home);
            pb.environment().put("PREFIX", prefix);
            pb.environment().put("TMPDIR", context.getCacheDir().getAbsolutePath());
            pb.environment().put("PATH", com.dsh.core.CoreEnvironment.buildSafePath(
                    new File(home, "runtime/bin"), new File(prefix, "bin"), System.getenv("PATH")));
            pb.environment().put("RISH_APPLICATION_ID", context.getPackageName());
            if (useRish) {
                pb.environment().remove("LD_LIBRARY_PATH");
                pb.environment().remove("LD_PRELOAD");
            } else {
                pb.environment().put("LD_LIBRARY_PATH", prefix + "/lib");
                pb.environment().put("TERMINFO", prefix + "/share/terminfo");
                pb.environment().put("OPENSSL_CONF", prefix + "/etc/tls/openssl.cnf");
                pb.environment().put("SSL_CERT_FILE", prefix + "/etc/tls/cert.pem");
                pb.environment().put("CURL_CA_BUNDLE", prefix + "/etc/tls/cert.pem");
                pb.environment().put("GIT_SSL_CAINFO", prefix + "/etc/tls/cert.pem");
                pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
                pb.environment().put("GIT_ATTR_NOSYSTEM", "1");
            }

            proc = pb.start();

            final InputStream outStream = proc.getInputStream();
            final InputStream errStream = proc.getErrorStream();
            Thread outThread = new Thread(() -> drainStream(outStream, stdoutBuf), "StdoutDrain");
            Thread errThread = new Thread(() -> drainStream(errStream, stderrBuf), "StderrDrain");
            outThread.start();
            errThread.start();

            boolean finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (finished) {
                exitCode = proc.exitValue();
                status = (exitCode == 0) ? "SUCCESS" : "FAILED";
            } else {
                proc.destroy();
                if (!proc.waitFor(200, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                }
                status = "TIMEOUT";
                stderrBuf.append("\n[Process timed out after ").append(timeoutMs).append("ms]");
            }
            outThread.join(500);
            errThread.join(500);
        } catch (Exception e) {
            status = "ERROR";
            stderrBuf.append("\nExecution exception: ").append(e.getMessage());
            Log.w(TAG, "exec error: " + e.getMessage());
        } finally {
            if (proc != null) {
                try {
                    proc.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
            execSlots.release();
        }

        long durationMs = System.currentTimeMillis() - startTime;
        String stdoutStr = stdoutBuf.toString().trim();
        String stderrStr = stderrBuf.toString().trim();

        CommandRecord record = new CommandRecord(cmdId, startTime, cmd, exitCode, durationMs, stdoutStr, stderrStr, status, source);
        if (history != null) {
            history.record(record);
        }

        if (BuildConfig.DEBUG) {
            String endMsg = String.format("[EXEC] DONE [%s] (exit=%d, %dms, status=%s)", cmdId, exitCode, durationMs, status);
            Log.d(TAG, endMsg);
            if (logBuffer != null) {
                logBuffer.append("exec", (exitCode == 0 ? "INFO" : "WARN"), endMsg);
                if (!stderrStr.isEmpty()) {
                    logBuffer.append("exec", "WARN", "[stderr] " + stderrStr);
                }
            }
        }

        JSONObject resp = record.toJson();
        try {
            resp.put("ok", "SUCCESS".equals(status));
        } catch (Exception ignored) {}
        return resp;
    }

    private static JSONObject errorResponse(String message) {
        JSONObject err = new JSONObject();
        try {
            err.put("ok", false);
            err.put("error", message);
        } catch (Exception ignored) {}
        return err;
    }

    private static void drainStream(InputStream in, StringBuilder out) {
        boolean truncated = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (truncated) {
                    continue;
                }
                if (out.length() + line.length() + 1 > MAX_OUTPUT_CHARS) {
                    truncated = true;
                    out.append("\n...[output truncated at ").append(MAX_OUTPUT_CHARS).append(" chars]");
                    continue;
                }
                if (out.length() > 0) {
                    out.append("\n");
                }
                out.append(line);
            }
        } catch (Exception ignored) {}
    }

    private String resolveRishPath() {
        File files = context.getFilesDir();
        File[] candidates = new File[]{
                new File(files, "usr/bin/rish"),
                new File(files, "runtime/bin/rish"),
                new File(files, "bin/rish")
        };
        for (File candidate : candidates) {
            if (candidate.exists() && candidate.canExecute()) {
                return candidate.getAbsolutePath();
            }
        }
        for (File candidate : candidates) {
            if (candidate.exists()) {
                return candidate.getAbsolutePath();
            }
        }
        return new File(files, "usr/bin/rish").getAbsolutePath();
    }
}
