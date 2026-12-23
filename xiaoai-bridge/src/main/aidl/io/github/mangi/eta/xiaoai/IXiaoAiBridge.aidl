package io.github.mangi.eta.xiaoai;

import io.github.mangi.eta.xiaoai.IXiaoAiRunCallback;

/**
 * Lightweight Binder bridge from the XiaoAi hook process to the Eta host process.
 * Only com.miui.voiceassist (or Eta itself) is accepted; the service verifies caller UID.
 */
interface IXiaoAiBridge {
    /** Whether Eta has a usable model configured. */
    boolean isReady();

    /** Start one conversation turn; requestJson carries prompt and runId. Returns the actual runId. */
    String startRun(String requestJson, IXiaoAiRunCallback callback);

    /** Cancel an in-flight run. */
    void cancelRun(String runId);
}
