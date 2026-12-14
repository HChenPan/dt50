package com.hchenpan.carplay.host.audio;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.hchenpan.carplay.common.audio.ScoSessionController;
import com.hchenpan.carplay.host.adb.Diag;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 双轨 SCO 顶棚麦调度器（4A-3，doc/41 3-x；专家预审 5 条红线全落码）。
 *
 * <p><b>红线一（双 API 轨物理隔离，SDK_INT ≥ 31 严格分支）</b>：
 * <ul>
 * <li>API 30 轨（DT50 联调机）：setMode(MODE_IN_COMMUNICATION) → startBluetoothSco() →
 *     广播 ACTION_SCO_AUDIO_STATE_UPDATED 死等 EXTRA_SCO_AUDIO_STATE == CONNECTED
 *     （<b>严禁 isBluetoothScoOn() 轮询提前判成</b>——MTK 坑，专家 Q-F）。</li>
 * <li>API 31+ 轨（小米 17 生产机）：放弃废弃的 startBluetoothSco()，改
 *     getAvailableCommunicationDevices() 找 TYPE_BLUETOOTH_SCO / TYPE_BLE_HEADSET →
 *     setCommunicationDevice() + OnCommunicationDeviceChangedListener（3.5s 生效超时兜底）。</li>
 * </ul>
 * <b>红线二</b>：CONNECTED 后 400ms 全零静音 AudioTrack，属性必须 USAGE_VOICE_COMMUNICATION +
 * CONTENT_TYPE_SPEECH + 16kHz 单声道（HFP/mSBC 标准采样率），否则混音器不路由进 SCO 通道预热失效。
 * <b>红线三</b>：能量门限与 8s 首声 deadline 解耦在 common {@link ScoSessionController}（纯 Java JVM 单测）；
 * deadline 仅在预热完成后启动；连续 3 帧（≈60ms）峰值超阈值取消 deadline，8s 未命中自动回退。
 * <b>红线四</b>：onScoReady / onScoFallbackOrReleased 钩子供 4A-4 挂 0xF1（MODE_IN_COMMUNICATION +
 * SCO 会引发媒体流路由切换，必须带内通知车机）。
 * <b>红线五</b>：releaseSco() 幂等，逆序释放（录音监控 → 静音预热 AudioTrack → 监听器 →
 * stopBluetoothSco/clearCommunicationDevice → setMode(NORMAL)）。
 *
 * <p>线程模型：单控制线程（HandlerThread "dual-track-sco"）持有全部状态迁移与 Android 资源操作；
 * 录音线程仅 read → post 帧；ScoSessionController 严格 confined 于控制线程。
 *
 * <p>设备验收触发（3-1~3-7）：PC 通道 <code>CMD:sco=start|stop</code>（HostService.dispatchCommand）；
 * 正式业务接线在 4A-4（MicMonitor → 切麦）。
 */
public final class DualTrackScoManager {

    public interface Listener {
        void onScoReady();

        void onScoFallbackOrReleased(String reason);
    }

    private static final int SAMPLE_RATE = 16_000;      // HFP/mSBC 宽带标准采样率
    private static final int FRAME_SAMPLES = 320;       // 20ms @16kHz
    private static final int WARMUP_SAMPLES =
            (int) (ScoSessionController.WARMUP_MS * SAMPLE_RATE / 1000L); // 6400 = 400ms
    private static final long API31_CONNECT_TIMEOUT_MS = 3500L;

    private final Context context;
    private final Listener listener;
    private final ScoSessionController controller;
    private final Handler control;
    private final HandlerThread thread;
    private final AtomicBoolean started = new AtomicBoolean(false);

    private AudioManager audioManager;
    private AudioTrack warmupTrack;
    private AudioRecord monitorRecord;
    private Thread monitorThread;
    private volatile boolean monitorRunning;
    private BroadcastReceiver scoReceiver;          // API30 轨
    private AudioManager.OnCommunicationDeviceChangedListener commListener; // API31 轨
    private Runnable pendingApi31Timeout;
    private Runnable pendingScoConnectTimeout; // API30 轨建立超时（6s，sticky 初始广播不判死）
    private Runnable pendingDeadline;
    private int sessionGen; // 会话代数：作废延迟执行的旧探针（控制线程单写）
    private volatile int monitorSessionId = -1; // 本应用监控探针 AudioSessionId（MicMonitor 自滤，4A-4 防自激）
    private volatile int probeSessionId = -1;   // 回退后路由探针 AudioSessionId（同为自身会话）
    // 已释放探针的会话 id 保留（不清回 -1）：AudioRecordingCallback 的配置快照可能迟到——
    // 探针仅活 ~200ms，回调到达时 id 若已被清即自滤失效 → 幽灵 ACTIVE（4-3 复测实证）。
    // 会话 id 全局递增，短时间内无碰撞风险。
    private volatile int lastMonitorSessionId = -1;
    private volatile int lastProbeSessionId = -1;

    public DualTrackScoManager(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.controller = new ScoSessionController(new ScoSessionController.Listener() {
            @Override
            public void onScoReady() {
                Diag.bp("H-SCO.首声命中", "hasDetectedValidAudio=true（8s deadline 取消）");
                DualTrackScoManager.this.listener.onScoReady();
            }

            @Override
            public void onScoFallbackOrReleased(String reason) {
                Diag.bp("H-SCO.回退/释放", "reason=" + reason);
                teardownAndroidSide(); // 回退/释放语义 = SCO 资源全量清理（幂等）
                // 3-4 铁证：回退后录音路由应 = BUILTIN_MIC(15)。stopBluetoothSco→AudioPolicy
                // 重路由为异步 IPC（基带 eSCO 断开 + 策略重路由需 500ms~1.5s），立即 probe 会读到
                // 残余 BLUETOOTH_SCO(7) 假象（2026-12-11 批次 1 实证）→ 延迟 2s 取真实路由（专家拍板）。
                final int gen = sessionGen;
                control.postDelayed(() -> {
                    if (gen == sessionGen) { // 2s 内开了新会话则作废旧探针，避免干扰新会话录音
                        probePostFallbackRoute();
                    }
                }, 2000L);
                DualTrackScoManager.this.listener.onScoFallbackOrReleased(reason);
            }
        });
        thread = new HandlerThread("dual-track-sco");
        thread.start();
        control = new Handler(thread.getLooper());
    }

    /** 幂等启动：重复调用忽略。 */
    public void startSco() {
        if (!started.compareAndSet(false, true)) {
            Diag.bp("H-SCO.启动", "忽略重复启动");
            return;
        }
        control.post(this::doStart);
    }

    /** 幂等释放（专家红线五）：逆序清理，可重入，未启动态也兜底清一次。 */
    public void releaseSco() {
        if (!started.compareAndSet(true, false)) {
            control.post(this::teardownAndroidSide);
            return;
        }
        control.post(() -> {
            try {
                controller.release(); // 活动态 → IDLE + RELEASED 钩子（钩子内已 teardown）
            } finally {
                teardownAndroidSide(); // 幂等兜底：controller 已 IDLE 但 Android 侧半开也清
            }
            Diag.bp("H-SCO.释放", "SCO 会话清理完成");
        });
    }

    /** 状态快照（UI/dump 用，跨线程安全）。 */
    public String getStateLabel() {
        return controller.getState() + (controller.hasDetectedValidAudio() ? "/已命中" : "");
    }

    /** 3-5 校准入口（CMD:sco=thresh=&lt;n&gt;；专家批次 2 观察值 600，定版后人声区间回填 doc/41 §五，4B 实车可再调）。 */
    public void setEnergyThreshold(int threshold) {
        control.post(() -> {
            controller.setEnergyThreshold(threshold);
            Diag.bp("H-SCO.阈值", "energyThreshold=" + threshold);
        });
    }

    /** 本应用全部录音会话 id（MicMonitor 自滤用，4A-4 防自激红线一；含近期已释放探针 id——防迟到配置快照穿透，无会话返回空数组）。 */
    public int[] selfCaptureSessionIds() {
        // 去重合并：活跃 monitor/probe + 各自最近一次已释放的 id（迟到快照防线）
        int[] all = {monitorSessionId, probeSessionId, lastMonitorSessionId, lastProbeSessionId};
        int[] out = new int[4];
        int n = 0;
        for (int v : all) {
            if (v >= 0) {
                boolean dup = false;
                for (int i = 0; i < n; i++) {
                    if (out[i] == v) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    out[n++] = v;
                }
            }
        }
        int[] res = new int[n];
        System.arraycopy(out, 0, res, 0, n);
        return res;
    }

    // ── 启动轨道 ──

    private void doStart() {
        sessionGen++; // 新会话代数：作废上一会话的延迟探针
        audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (!controller.start()) {
            Diag.bp("H-SCO.状态不匹配", "start 被状态机拒绝");
            started.set(false);
            return;
        }
        boolean api31 = Build.VERSION.SDK_INT >= 31;
        Diag.bp("H-SCO.启动", "api=" + Build.VERSION.SDK_INT
                + " 轨道=" + (api31 ? "CommunicationDevice" : "ClassicSco"));
        if (api31) {
            startApi31Track();
        } else {
            startApi30Track();
        }
    }

    /** API 30 轨：经典 SCO 广播死等（严禁 isBluetoothScoOn 轮询）。 */
    private void startApi30Track() {
        audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        scoReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                int s = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED);
                control.post(() -> onScoBroadcastState(s));
            }
        };
        IntentFilter scoFilter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(scoReceiver, scoFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(scoReceiver, scoFilter);
        }
        audioManager.startBluetoothSco();
        Diag.bp("H-SCO.API30轨道", "setMode(IN_COMMUNICATION)+startBluetoothSco 已发，死等广播 CONNECTED");
    }

    private void onScoBroadcastState(int scoState) {
        if (scoState == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
            handleScoConnected("API30广播");
        } else if (scoState == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
            // 注册广播后系统立即回发当前 SCO 态（sticky 初始通知）：CONNECTING 期收到的
            // DISCONNECTED = "尚未建立"，严禁当断链杀会话（否则 startBluetoothSco 后 4ms 被
            // 误杀——2026-12-11 3-1 首测实证）。仅 WARMING/LISTENING/READY（确有连接可丢）才回退。
            ScoSessionController.State st = controller.getState();
            if (st == ScoSessionController.State.WARMING || st == ScoSessionController.State.LISTENING
                    || st == ScoSessionController.State.READY) {
                controller.onScoDisconnected();
            } else if (st == ScoSessionController.State.CONNECTING) {
                armScoConnectTimeout(); // HFP 缺失/建立失败兜底：6s 仍 CONNECTING 才判死
            }
        }
    }

    /** API30 轨建立超时兜底：> TWS eSCO 建立 1.5~3.5s 上限的 6s 内无 CONNECTED 才判死。 */
    private void armScoConnectTimeout() {
        if (pendingScoConnectTimeout != null) {
            return; // 已武装
        }
        pendingScoConnectTimeout = () -> {
            pendingScoConnectTimeout = null;
            if (controller.getState() == ScoSessionController.State.CONNECTING) {
                Diag.bp("H-SCO.API30轨道", "6s 内未收到 CONNECTED（HFP 未建立）→ 回退");
                controller.onScoDisconnected();
            }
        };
        control.postDelayed(pendingScoConnectTimeout, 6000L);
    }

    private void cancelScoConnectTimeout() {
        if (pendingScoConnectTimeout != null) {
            control.removeCallbacks(pendingScoConnectTimeout);
            pendingScoConnectTimeout = null;
        }
    }

    /** API 31+ 轨：通信设备路由 + 生效回调 + 3.5s 超时兜底。 */
    private void startApi31Track() {
        List<AudioDeviceInfo> devices = audioManager.getAvailableCommunicationDevices();
        AudioDeviceInfo target = null;
        for (AudioDeviceInfo d : devices) {
            if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || d.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                target = d;
                break;
            }
        }
        if (target == null) {
            Diag.bp("H-SCO.API31轨道", "通信设备列表无 SCO/BLE_HEADSET（size=" + devices.size() + "）→ 回退");
            controller.onScoDisconnected();
            return;
        }
        boolean ok = audioManager.setCommunicationDevice(target);
        Diag.bp("H-SCO.API31轨道", "setCommunicationDevice(type=" + target.getType()
                + " name=" + target.getProductName() + ")=" + ok);
        commListener = device -> control.post(() -> {
            if (device != null && (device.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || device.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
                handleScoConnected("API31回调");
            }
        });
        audioManager.addOnCommunicationDeviceChangedListener(command -> control.post(command), commListener);
        pendingApi31Timeout = () -> {
            if (controller.getState() == ScoSessionController.State.CONNECTING) {
                Diag.bp("H-SCO.API31轨道", "3.5s 内通信设备未生效 → 回退");
                controller.onScoDisconnected();
            }
        };
        control.postDelayed(pendingApi31Timeout, API31_CONNECT_TIMEOUT_MS);
    }

    private void cancelApi31Timeout() {
        if (pendingApi31Timeout != null) {
            control.removeCallbacks(pendingApi31Timeout);
            pendingApi31Timeout = null;
        }
    }

    // ── 连接后：预热 → 门控 → 录音监控 ──

    private void handleScoConnected(String via) {
        if (!controller.onScoConnected(SystemClock.elapsedRealtime())) {
            Diag.bp("H-SCO.状态不匹配", "CONNECTED 被状态机忽略（via=" + via + "，重复回调属正常）");
            return;
        }
        cancelApi31Timeout();
        Diag.bp("H-SCO.SCO已连接", "via=" + via + " → 400ms 静音预热（红线二属性）");
        runWarmup();
    }

    private void runWarmup() {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION) // 红线二：否则不路由进 SCO
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build();
        int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        warmupTrack = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(Math.max(minBuf, WARMUP_SAMPLES * 2))
                .build();
        if (warmupTrack.getState() != AudioTrack.STATE_INITIALIZED) {
            Diag.bp("H-SCO.预热失败", "AudioTrack 未初始化 → 回退");
            warmupTrack.release();
            warmupTrack = null;
            controller.onScoDisconnected();
            return;
        }
        warmupTrack.play();
        short[] silence = new short[WARMUP_SAMPLES]; // 400ms 全零
        int written = warmupTrack.write(silence, 0, silence.length, AudioTrack.WRITE_BLOCKING);
        // WRITE_BLOCKING 只保证入队（实测 ~31ms），静音流真正排空上 SCO 线材需 ~400ms——
        // 必须等排空完成再 stop（否则未播部分被丢弃，预热名存实亡），且 deadline 语义忠实
        // "预热 400ms 完成后才启动"。
        SystemClock.sleep(ScoSessionController.WARMUP_MS);
        warmupTrack.stop();
        warmupTrack.release();
        warmupTrack = null;
        long now = SystemClock.elapsedRealtime();
        boolean gate = controller.onWarmupComplete(now);
        Diag.bp("H-SCO.预热完成", "written=" + written + " samples 门控启动=" + gate);
        if (!gate) {
            return;
        }
        pendingDeadline = () -> controller.onDeadlineElapsed(SystemClock.elapsedRealtime());
        control.postDelayed(pendingDeadline, ScoSessionController.FIRST_SOUND_DEADLINE_MS);
        startMonitor();
    }

    /** 录音监控线程：VOICE_COMMUNICATION 源 16k 单声道，帧 → 控制线程喂状态机。 */
    private void startMonitor() {
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            monitorRecord = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(minBuf * 4, FRAME_SAMPLES * 2 * 8))
                    .build();
        } catch (Exception e) {
            Diag.bp("H-SCO.录音失败", e + "（无帧喂入 → 8s deadline 兜底回退）");
            return;
        }
        if (monitorRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            Diag.bp("H-SCO.录音失败", "AudioRecord 未初始化 → 8s deadline 兜底回退");
            monitorRecord.release();
            monitorRecord = null;
            return;
        }
        monitorRunning = true;
        monitorRecord.startRecording();
        monitorSessionId = monitorRecord.getAudioSessionId(); // 4A-4：MicMonitor 自滤数据源
        lastMonitorSessionId = monitorSessionId;              // 迟到快照防线：id 永不清回 -1
        final AudioRecord rec = monitorRecord;
        monitorThread = new Thread(() -> {
            short[] buf = new short[FRAME_SAMPLES];
            int frameIdx = 0; // 总帧号
            int logged = 0; // 3-5 校准：门控后前 25 帧（≈500ms）逐帧记录峰值（瞬态 + 稳态底噪对照）
            while (monitorRunning) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) {
                    continue; // 瞬时错误容忍；monitorRunning=false 时退出
                }
                int peak = 0;
                for (int i = 0; i < n; i++) {
                    int v = buf[i] < 0 ? -buf[i] : buf[i];
                    if (v > peak) {
                        peak = v;
                    }
                }
                if (logged < 25) {
                    Diag.bp("H-SCO.能量采样", "帧#" + frameIdx + " peak=" + peak);
                    logged++;
                } else if (peak >= 300) {
                    // 人声候选：稳态底噪实测上限 222（批次 1），≥300 的人声帧逐帧留样供 3-5 定版
                    Diag.bp("H-SCO.能量采样", "帧#" + frameIdx + " peak=" + peak + "（人声候选）");
                }
                frameIdx++;
                final short[] copy = new short[n];
                System.arraycopy(buf, 0, copy, 0, n);
                control.post(() -> controller.onPcmFrame(copy, n));
            }
        }, "dual-track-sco-monitor");
        monitorThread.start();
        Diag.bp("H-SCO.门控开始", "录音监控启动（8s 首声 deadline 计时中，能量阈值="
                + controller.getEnergyThreshold() + " 可调）");
        Diag.bp("H-SCO.路由断言", "monitor routedDevice=" + deviceTypeName(rec.getRoutedDevice())
                + "（3-1 铁证，应为 BLUETOOTH_SCO(7)）");
    }

    /** 3-4 铁证：回退/释放后新开探针录音，路由应回落 BUILTIN_MIC(15)。 */
    private void probePostFallbackRoute() {
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord probe = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf, 1280))
                    .build();
            if (probe.getState() == AudioRecord.STATE_INITIALIZED) {
                probeSessionId = probe.getAudioSessionId(); // 4A-4：探针也是自身会话，MicMonitor 需自滤
                lastProbeSessionId = probeSessionId;        // 迟到快照防线
                Diag.bp("H-SCO.路由断言", "回退后 probe routedDevice="
                        + deviceTypeName(probe.getRoutedDevice()) + "（3-4 应为 BUILTIN_MIC(15)）");
            }
            probe.release();
            probeSessionId = -1; // 活跃 id 失效（lastProbeSessionId 保留）
        } catch (Exception e) {
            Diag.bp("H-SCO.路由断言", "probe 失败: " + e);
        }
    }

    private static String deviceTypeName(AudioDeviceInfo d) {
        if (d == null) {
            return "null";
        }
        int t = d.getType();
        String name;
        if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            name = "BLUETOOTH_SCO";
        } else if (t == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
            name = "BUILTIN_MIC";
        } else {
            name = "type" + t;
        }
        return name + "(" + t + ")";
    }

    // ── 清理（专家红线五，幂等，逆序） ──

    private void teardownAndroidSide() {
        monitorRunning = false;
        if (monitorRecord != null) { // 录音监控（最晚获取，最先释放）
            try {
                monitorRecord.stop();
            } catch (Exception ignored) {
            }
            monitorRecord.release();
            monitorRecord = null;
        }
        monitorSessionId = -1; // 活跃 id 失效（lastMonitorSessionId 保留供迟到快照自滤）
        monitorThread = null;
        if (warmupTrack != null) { // 红线五第 1 顺位：静音预热 AudioTrack
            try {
                warmupTrack.stop();
            } catch (Exception ignored) {
            }
            warmupTrack.release();
            warmupTrack = null;
        }
        cancelApi31Timeout();
        cancelScoConnectTimeout();
        if (pendingDeadline != null) {
            control.removeCallbacks(pendingDeadline);
            pendingDeadline = null;
        }
        if (scoReceiver != null) { // 红线五第 2 顺位：取消监听器
            try {
                context.unregisterReceiver(scoReceiver);
            } catch (Exception ignored) {
            }
            scoReceiver = null;
        }
        if (commListener != null && audioManager != null && Build.VERSION.SDK_INT >= 31) {
            try {
                audioManager.removeOnCommunicationDeviceChangedListener(commListener);
            } catch (Exception ignored) {
            }
            commListener = null;
        }
        if (audioManager != null) { // 红线五第 3/4 顺位：停 SCO → 恢复 MODE
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    audioManager.clearCommunicationDevice();
                } else {
                    audioManager.stopBluetoothSco();
                }
            } catch (Exception e) {
                Diag.bp("H-SCO.清理异常", String.valueOf(e));
            }
            try {
                audioManager.setMode(AudioManager.MODE_NORMAL);
            } catch (Exception ignored) {
            }
        }
    }
}
