package io.github.mangi.eta.xiaoai;

/**
 * Streaming callback from the Eta host process to the XiaoAi hook process.
 * eventJson / resultJson fields are produced by XiaoAiBridgeCodec.
 */
interface IXiaoAiRunCallback {
    void onEvent(String eventJson);

    void onResult(String resultJson);
}
