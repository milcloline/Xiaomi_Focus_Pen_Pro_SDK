package io.github.milcloline.focuspen

import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BLE の接続状態遷移・購読順・書き込み直列化・ACK 照合を持つ。Android 非依存。
 *
 * 実機の挙動は [GattTransport]（実装は [AndroidGattTransport]）越しに再現し、
 * JVM テストでは実測フレームを再生するフェイクを差し込む。
 *
 * 状態遷移（実測どおり）:
 * ```
 * IDLE → CONNECTING → DISCOVERING → SUBSCRIBING → READY
 *   ↑         ↑(MTU 要求)  ↑(discoverServices)  ↑(fe12 → 電池 の CCCD 書き込み完了)
 *   └─────────┴──────────── 切断 / エラー / close / markDisconnected
 * ```
 */
internal class PenGattLink(
    private val transport: GattTransport,
    private val delegate: Delegate,
    /** コマンド書き込み後、期待 ACK と一致するフレームを typed イベントに流さない窓（ms） */
    private val ackEventWindowMs: Long = 1_200,
    /** MTU 応答の待ち上限（超えたら discoverServices へ進む） */
    private val mtuTimeoutMs: Long = 2_000,
) : GattTransport.Callback {

    enum class State { IDLE, CONNECTING, DISCOVERING, SUBSCRIBING, READY }

    interface Delegate {
        /** notify 購読まで完了（実機では init 再生のトリガー） */
        fun onReady()
        fun onDisconnected()
        /** fe12 フレーム（ACK 含む）。isAwaitedAck=true は書き込み直後の期待 ACK（typed イベントに流さない） */
        fun onFrame(value: ByteArray, isAwaitedAck: Boolean)
        fun onBattery(levelPercent: Int)
        fun onError(status: Int, message: String)
        /** 接続状態が変わった（購読完了で READY） */
        fun onStateChanged(state: State) {}
    }

    @Volatile
    var state: State = State.IDLE
        private set

    val isReady: Boolean get() = state == State.READY

    private val ackQueue = ArrayBlockingQueue<ByteArray>(32)

    // GATT スレッド（onServicesDiscovered / onDescriptorWrite）と
    // disconnect() の呼び出しスレッドの両方から触られるため @Volatile
    @Volatile private var subscribeQueue: List<UUID> = emptyList()
    @Volatile private var subscribeIdx = 0

    /**
     * 直前に書いたコマンドの期待 ACK 先頭バイト（「コマンド先頭 | 0x80」）と、
     * それを ACK として扱う窓の期限。
     *
     * ★実測: vibrate（`5E`）の ACK は `DE` で、EVT_GEST_START（0xDE）と同バイトのため、
     *   この窓内の一致フレームを typed イベントに流すと振動のたびに
     *   `onGestureEvent(0xDE)` が誤発火する（2026-11-30 実機確認）。
     */
    @Volatile private var expectedAckByte: Int = -1
    @Volatile private var ackWindowUntilNanos = 0L

    /**
     * GATT 書き込みの直列化キュー。
     * vibrate / init / enableImuStream が同時に走っても GATT の書き込み順が守られ、
     * 欠落しないようにする（GATT は連続 write を取りこぼすことがある）。
     */
    @Volatile private var writeExec = newWriteExec()
    @Volatile private var timer = newTimer()
    @Volatile private var closed = false

    /** MTU 応答待ちのタイムアウト（onMtuChanged が来ないリンクでも discover に進める） */
    @Volatile private var mtuTimeoutFuture: ScheduledFuture<*>? = null

    /**
     * この接続で discoverServices を要求済みか（[onConnected] で false に戻す）。
     *
     * MTU 応答・requestMtu の失敗・タイムアウトのどの経路から来ても discover を
     * 1 回に固定する。タイムアウト後に onMtuChanged が遅れて届いても二重に走らない。
     *
     * GATT スレッド（[onMtuChanged]）とタイマースレッド（MTU タイムアウト）から
     * 同時に呼ばれ得るため、確認と更新は [AtomicBoolean.compareAndSet] で 1 回に絞る。
     */
    private val discoverRequested = AtomicBoolean(false)

    private fun newWriteExec() = Executors.newSingleThreadExecutor { r -> Thread(r, "pen-write") }
    private fun newTimer() = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "pen-timer") }

    /** @return false = Bluetooth アダプタが無い。close() 後の再接続では実行キューも作り直す */
    fun connect(address: String): Boolean {
        closed = false
        if (writeExec.isShutdown) writeExec = newWriteExec()
        if (timer.isShutdown) timer = newTimer()
        setState(State.CONNECTING)
        val started = transport.connect(address, this)
        if (!started) state = State.IDLE
        return started
    }

    fun disconnect() {
        transport.disconnect()
        setState(State.IDLE)
        subscribeQueue = emptyList()
        subscribeIdx = 0
    }

    /** このリンクのリソースを解放する（再接続は [connect] で可能） */
    fun close() {
        closed = true
        writeExec.shutdownNow()
        timer.shutdownNow()
        transport.close()
        setState(State.IDLE)
    }

    /** BT OFF など、トランスポートを閉じずに「未接続」として扱う */
    fun markDisconnected() {
        setState(State.IDLE)
    }

    fun clearAcks() {
        ackQueue.clear()
    }

    /**
     * fe11 へ 1 コマンドを送る（直列化キュー経由）。
     * @return キューに受け付けたら true。未接続・close 後は false。
     */
    fun write(data: ByteArray): Boolean {
        if (!isReady || closed) return false
        return try {
            writeExec.execute {
                if (!isReady) return@execute
                try {
                    // 期待 ACK を先に覚えてから書き込む（ACK 窓は書き込み時点で開始）
                    expectedAckByte = (data[0].toInt() and 0xFF) or 0x80
                    ackWindowUntilNanos = System.nanoTime() +
                        TimeUnit.MILLISECONDS.toNanos(ackEventWindowMs)
                    if (!transport.writeCharacteristic(PenUuids.CHR_FE11, data)) {
                        delegate.onError(-1, "writeCharacteristic rejected")
                    }
                    // GATT が連続 write を取りこぼさないよう最小限の間隔を空ける
                    Thread.sleep(30)
                } catch (e: SecurityException) {
                    setState(State.IDLE)
                    delegate.onError(-1, "writeCharacteristic: ${e.message}")
                } catch (_: InterruptedException) {
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    /**
     * [value] が「直前に書いたコマンドの期待 ACK」と ACK 待ち窓内で一致するか。
     *
     * true のフレームは ACK として扱い、typed イベント（onGestureEvent / onSqueeze 等）
     * に**流さないこと**。生フレーム（onRawFe12Frame）への配送は従来どおり行う。
     *
     * 一致したら ACK として**消費**し、その場で ACK 待ち窓を閉じる（[ackWindowUntilNanos] = 0）。
     * 同じ書き込みに対する 2 個目以降のフレームは ACK にならないので、窓の残り時間だけ
     * 実イベント（例: `DE` = EVT_GEST_START）が typed イベントから落ちることはない。
     * 呼び出しは 1 フレームにつき 1 回まで。
     *
     * ★実測例: vibrate（`5E`）の ACK `DE` は EVT_GEST_START（0xDE）と同バイト。
     */
    fun consumeAwaitedAck(value: ByteArray): Boolean {
        val until = ackWindowUntilNanos
        if (until == 0L || System.nanoTime() > until) return false
        val expected = expectedAckByte
        if (expected < 0 || value.isEmpty()) return false
        if ((value[0].toInt() and 0xFF) != expected) return false
        // 一致した 1 フレームだけを ACK として扱い、窓を閉じる。
        // 開けたままにすると、その後に来た同バイトの実イベント（例: DE = EVT_GEST_START）まで
        // 窓の残り時間（既定 1.2 秒）だけ typed イベントから落ちてしまう。
        ackWindowUntilNanos = 0L
        return true
    }

    /** ACK を待つ。先頭バイトが「コマンド先頭バイト | 0x80」のフレームだけを採用する */
    fun awaitAck(cmdFirst: Byte, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val remain = deadline - System.nanoTime()
            if (remain <= 0) return false
            // ブロッキング取得（ACK 欠落時に 1 コアを占有しない）
            val frame = try {
                ackQueue.poll(remain, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } ?: return false
            if (PenProtocol.isAckFor(cmdFirst, frame)) return true
        }
    }

    // ---- MTU 応答待ちタイムアウト ----

    private fun scheduleMtuTimeout() {
        cancelMtuTimeout()
        mtuTimeoutFuture = timer.schedule({
            discoverOnce()
        }, mtuTimeoutMs, TimeUnit.MILLISECONDS)
    }

    /** DISCOVERING のあいだ 1 回だけ discoverServices を呼ぶ */
    private fun discoverOnce() {
        if (state != State.DISCOVERING) return
        // 複数スレッドから同時に来ても、CAS に勝った 1 回だけが discoverServices を呼ぶ
        if (!discoverRequested.compareAndSet(false, true)) return
        try { transport.discoverServices() } catch (_: SecurityException) {}
    }

    private fun cancelMtuTimeout() {
        mtuTimeoutFuture?.cancel(false)
        mtuTimeoutFuture = null
    }

    private fun setState(next: State) {
        if (state != next) {
            state = next
            delegate.onStateChanged(next)
        }
    }

    // ============================================================
    // GattTransport.Callback（実機の GATT スレッドから呼ばれる）
    // ============================================================

    override fun onConnected() {
        discoverRequested.set(false)   // 接続ごとに discover は 1 回だけ
        setState(State.DISCOVERING)
        // MTU はベストエフォート。要求が受け付けられない場合は即 discover へ進む
        val requested = try { transport.requestMtu(517) } catch (_: SecurityException) { false }
        if (!requested) {
            discoverOnce()
            return
        }
        // 応答（onMtuChanged）が来ない端末・リンクでも discover に進めるようタイムアウトを張る
        scheduleMtuTimeout()
    }

    override fun onConnectFailed(status: Int) {
        setState(State.IDLE)
        delegate.onError(status, "connect status=$status")
    }

    override fun onDisconnected(status: Int) {
        setState(State.IDLE)
        if (status != 0) delegate.onError(status, "disconnect status=$status")
        delegate.onDisconnected()
    }

    override fun onMtuChanged(mtu: Int, status: Int) {
        cancelMtuTimeout()
        // status != 0（MTU 交渉失敗）でもデフォルト MTU で続行する（書き込みは可能）。
        // タイムアウト経由で discover 済み、または READY 以降に遅れて届いた場合は無視する
        // （ここで setState(DISCOVERING) すると READY から状態が後退する）
        discoverOnce()
    }

    override fun onServicesDiscovered(status: Int, services: PenGattServices) {
        if (status != 0) {
            delegate.onError(status, "discoverServices status=$status")
            return
        }
        if (!services.hasCommand || !services.hasEvents) {
            // サービスが見つからないまま「接続済み」にすると無言で死ぬ
            delegate.onError(-1, "pen GATT service not found (fe10/fe11/fe12)")
            return
        }
        subscribeQueue = if (services.hasBattery) {
            listOf(PenUuids.CHR_FE12, PenUuids.CHR_BAT)
        } else {
            listOf(PenUuids.CHR_FE12)
        }
        subscribeIdx = 0
        setState(State.SUBSCRIBING)
        subscribeNext(0)
    }

    override fun onDescriptorWrite(uuid: UUID, status: Int) {
        if (status != 0) {
            // 購読失敗を「接続済み」として扱わない（notify が来ないまま READY になるのを防ぐ）
            delegate.onError(status, "notify subscribe failed ($uuid)")
            return
        }
        subscribeNext(subscribeIdx + 1)
    }

    override fun onCharacteristicChanged(uuid: UUID, value: ByteArray) {
        if (value.isEmpty()) return
        if (uuid == PenUuids.CHR_BAT) {
            delegate.onBattery(value[0].toInt() and 0xFF)
            return
        }
        if (uuid != PenUuids.CHR_FE12) return
        if ((value[0].toInt() and 0x80) != 0) {
            // 満杯のときは最古を捨てて新しい ACK を優先する（awaitAck が最新の応答を
            // 取りこぼさないようにする。ACK は 1 コマンド 1 フレームなので古い分は不要）
            while (!ackQueue.offer(value)) ackQueue.poll()
        }
        delegate.onFrame(value, consumeAwaitedAck(value))
    }

    private fun subscribeNext(idx: Int) {
        if (idx >= subscribeQueue.size) {
            subscribeIdx = idx
            setState(State.READY)
            delegate.onReady()
            return
        }
        val uuid = subscribeQueue[idx]
        subscribeIdx = idx
        try {
            transport.setNotification(uuid, true)
            if (!transport.writeDescriptor(uuid, true)) {
                // writeDescriptor の false = CCCD 記述子が見つからない（同期失敗）。
                // fe12（必須）はこれを「接続済み」として偽装せずエラーにして
                // SUBSCRIBING のまま止める（notify が来ない READY を防ぐ）。
                // 電池（CHR_BAT）は任意の購読なので従来どおり読み飛ばす。
                if (uuid == PenUuids.CHR_FE12) {
                    delegate.onError(-1, "notify subscribe rejected ($uuid)")
                    return
                }
                subscribeNext(idx + 1)
            }
        } catch (e: SecurityException) {
            // 握り潰すと購読が途中で止まり、awaitConnected がタイムアウトまで待つだけになる
            delegate.onError(-1, "notify subscribe: ${e.message}")
        }
    }
}
