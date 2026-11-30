package io.github.milcloline.focuspen

import android.util.Log

/**
 * SDK 内部ログ。出力レベルは [FocusPenSdk.logLevel] で制御する。
 * 既定は WARN（ペンの MAC やフレーム内容は INFO/DEBUG でのみ出る）。
 */
internal object PenLog {
    @Volatile
    var level: FocusPenSdk.LogLevel = FocusPenSdk.LogLevel.WARN

    fun e(tag: String, msg: String) {
        if (level.ordinal >= FocusPenSdk.LogLevel.ERROR.ordinal) Log.e(tag, msg)
    }

    fun w(tag: String, msg: String) {
        if (level.ordinal >= FocusPenSdk.LogLevel.WARN.ordinal) Log.w(tag, msg)
    }

    fun i(tag: String, msg: String) {
        if (level.ordinal >= FocusPenSdk.LogLevel.INFO.ordinal) Log.i(tag, msg)
    }

    fun d(tag: String, msg: String) {
        if (level.ordinal >= FocusPenSdk.LogLevel.DEBUG.ordinal) Log.d(tag, msg)
    }
}

/** 押し込みの配信元ポリシー（[SqueezeSource] の判定を JVM でテストするための純粋ロジック） */
internal object SqueezeRouting {
    fun fromBle(source: SqueezeSource): Boolean = source != SqueezeSource.KEY_EVENT
    fun fromKeyEvent(source: SqueezeSource): Boolean = source != SqueezeSource.BLE
}

/**
 * init シーケンスの実行（ACK 待ち・1 コマンドにつき 1 回の再送）。
 * Android に依存しないため、書き込みと ACK 待ちを差し替えて JVM でテストする。
 */
internal class PenInitRunner(
    private val write: (ByteArray) -> Boolean,
    private val awaitAck: (Byte, Long) -> Boolean,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    private val ackTimeoutMs: Long = 1200,
    private val commandGapMs: Long = 60,
    private val retriesPerCommand: Int = 1,
) {
    /** @param abortedAt 送信できなくなったコマンドの index（完走なら null） */
    data class Result(val acked: Int, val total: Int, val abortedAt: Int?)

    fun run(
        seq: List<ByteArray>,
        onStep: ((step: Int, cmd: ByteArray, acked: Boolean) -> Unit)? = null,
    ): Result {
        var ok = 0
        for ((i, cmd) in seq.withIndex()) {
            var acked = false
            var attempt = 0
            while (attempt <= retriesPerCommand) {
                if (!write(cmd)) return Result(ok, seq.size, i)
                acked = awaitAck(cmd[0], ackTimeoutMs)
                onStep?.invoke(i + 1, cmd, acked)
                if (acked) break
                attempt++
            }
            if (acked) ok++
            sleepMs(commandGapMs)
        }
        return Result(ok, seq.size, null)
    }
}
