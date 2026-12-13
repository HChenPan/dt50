package com.hchenpan.carplay.host;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Network;

import com.hchenpan.carplay.host.adb.Diag;
import com.hchenpan.carplay.host.adb.MdnsAdbDiscovery;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.hchenpan.carplay.host.adb.AdbKeyManager;
import com.hchenpan.carplay.host.adb.LogServer;
import com.hchenpan.carplay.host.adb.MdnsAdbDiscovery;
import com.hchenpan.carplay.host.adb.PairingFlow;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 纯 UI 壳（doc/15 步骤 1，HostService 承载连接生命周期）：
 *  - 输入/按钮/日志显示；自连/拉起/停止/自动模式 → HostService 静态入口（单一所有者）
 *  - 配对（需 UI 输入配对码）保留在本 Activity
 *  - onDestroy 不关流：连接归 HostService 持有，UI 死亡不中断投屏
 *  - extras 联调通道保留（cmd=keys/discover/pair 本地；connect/launch/stop/auto/stopauto → HostService）
 */
public class MainActivity extends Activity {

    private TextView stateView;
    private TextView hudView;
    private TextView logView;
    private EditText ipInput, connPort, pairPort, codeInput, receiverIp;
    private LinearLayout guideBox;

    private static final String PREFS = "mirror";
    private static final String DEF_IP = "172.16.1.115";          // 手机自身无线调试地址（被控端自连目标）
    private static final String DEF_CONN_PORT = "42485";          // 无线调试端口（重启后可能变化）
    private static final String DEF_RECEIVER_IP = "172.16.1.116"; // 接收端 = 控制端 DT50（server 出站目标）

    private android.content.SharedPreferences prefs;
    /** 配对流程独立小线程池（配对需要 UI 输入码，不走 HostService） */
    private final ExecutorService pairExecutor = Executors.newSingleThreadExecutor();

    /**
     * 定位权限两步递进申请（2026-12-04 专家铁律）：
     * Android 11+ 把 ACCESS_FINE_LOCATION 与 ACCESS_BACKGROUND_LOCATION 放同一数组
     * requestPermissions → 系统静默拒绝整个请求（连弹窗都不出）。
     * 第一步：只申请 FINE（拿"仅在使用中允许"）+ 其他非定位权限；
     * 第二步：结果回调后单独申请 BACKGROUND → 系统跳转应用专属定位权限页，
     * 页面上此时才会渲染"始终允许"供用户手动勾选。
     */
    private void requestLocationTwoStep() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.NEARBY_WIFI_DEVICES,
                    android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else if (checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // FINE 已有（历史版本授权）：直接补第二步
            requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 2);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1) {
            boolean fineOk = false;
            for (int i = 0; i < permissions.length; i++) {
                if (android.Manifest.permission.ACCESS_FINE_LOCATION.equals(permissions[i])
                        && grantResults[i] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    fineOk = true;
                }
            }
            if (fineOk && checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                // 两步递进第二步：单独申请，系统跳设置页出现"始终允许"
                requestPermissions(new String[]{
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION}, 2);
            }
        } else if (requestCode == 2) {
            boolean bgOk = grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            Diag.event("perm", "后台定位第二步结果 granted=" + bgOk
                    + (bgOk ? "（始终允许 ✓ 息屏后台扫描就绪）" : "（用户未勾选始终允许）"));
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestLocationTwoStep();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);

        TextView title = new TextView(this);
        title.setText("MirrorHost 被控端");
        title.setTextSize(18f);
        root.addView(title);

        stateView = new TextView(this);
        stateView.setTextSize(16f);
        stateView.setTextColor(Color.rgb(0, 160, 0));
        stateView.setPadding(0, 8, 0, 8);
        root.addView(stateView);

        hudView = new TextView(this);
        hudView.setTextSize(12f);
        hudView.setTextColor(Color.DKGRAY);
        root.addView(hudView);

        guideBox = new LinearLayout(this);
        guideBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(guideBox);

        ipInput = mkInput("手机 IP（无线调试页/配对弹框相同）", InputType.TYPE_CLASS_PHONE);
        ipInput.setVisibility(View.GONE); // 【4B-3 交互】默认隐藏：FSM 自动化后仅配对引导时按"配对"显示
        root.addView(ipInput);
        connPort = mkInput("连接端口（无线调试主页）", InputType.TYPE_CLASS_NUMBER);
        connPort.setVisibility(View.GONE); // 自动化后无手动场景，永久隐藏（prefs 同步保留）
        root.addView(connPort);
        pairPort = mkInput("配对端口（配对码弹框）", InputType.TYPE_CLASS_NUMBER);
        pairPort.setVisibility(View.GONE);
        root.addView(pairPort);
        codeInput = mkInput("6 位配对码（弹框打开期间有效）", InputType.TYPE_CLASS_NUMBER);
        codeInput.setVisibility(View.GONE);
        root.addView(codeInput);
        receiverIp = mkInput("接收端 IP（server 出站目标）", InputType.TYPE_CLASS_PHONE);
        receiverIp.setVisibility(View.GONE); // FSM 自动取 GO IP，永久隐藏
        root.addView(receiverIp);

        // 输入即持久化（HostService 从 prefs 读取，单一数据源）
        addPrefSync(ipInput, "ip");
        addPrefSync(connPort, "connPort");
        addPrefSync(receiverIp, "receiverIp");
        addPrefSync(pairPort, "pairPort");

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        // 【4B-3 交互】"配对"改为配对输入框显隐切换（FSM 自动化后仅首装/换机需要）；
        // 码满 6 位自动触发配对（零点击闭环）；自连/拉起/自动模式已被 FSM 接管——
        // 从界面移除（HostService 公开方法保留，CMD 通道照常）
        row.addView(mkButton("配对", v -> {
            boolean show = pairPort.getVisibility() == View.GONE;
            ipInput.setVisibility(show ? View.VISIBLE : View.GONE);
            pairPort.setVisibility(show ? View.VISIBLE : View.GONE);
            codeInput.setVisibility(show ? View.VISIBLE : View.GONE);
            log(show ? "配对输入已显示（打开无线调试弹框后输入 6 位码，自动发起）" : "配对输入已隐藏");
        }));
        // 【doc/34-P2 2026-12-09】码满 6 位自动触发配对——用户输完即发起，零点击闭环
        codeInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (s != null && s.length() == 6) {
                    Diag.bp("PAIR.码输入", "codeLength=6 → 自动触发配对（零点击闭环）");
                    pairExecutor.execute(() -> {
                        try {
                            stepPair();
                        } catch (Exception e) {
                            log("✗ 自动配对异常: " + e);
                        }
                    });
                }
            }
        });
        row.addView(mkButton("停止", v -> HostService.stop()));
        root.addView(row);

        ScrollView scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextColor(Color.rgb(0, 130, 0));
        logView.setTextSize(11f);
        logView.setTextIsSelectable(true);
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        sInstance = this;
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        loadPrefs();
        renderIdle();

        // 前台服务承载连接生命周期（必须在 cmd 分发前启动，否则静态入口 no-op）
        HostService.start(this);

        // 联调基建（幂等）
        LogServer.start();
        // UI 命令钩子：HostService 把 pair/discover/keys 转发到这里
        MainActivity.setUiCommandHandler(MainActivity::dispatchUiCommand);
        // 状态/日志回显
        HostService.setUiListener(this, new HostService.UiListener() {
            @Override
            public void onLog(String line) {
                runOnUiThread(() -> {
                    logView.append(">" + line + "\n");
                    if (logView.length() > 12000) {
                        int over = logView.length() - 12000;
                        logView.setText(logView.getText().subSequence(over, logView.length()));
                    }
                });
            }

            @Override
            public void onState(String stateLabel, String hud) {
                runOnUiThread(() -> {
                    stateView.setText("状态: " + stateLabel);
                    hudView.setText(hud);
                });
            }
        });

        // cmd extras 联调通道（保留原语义；连接类命令委派 HostService）
        applyExtras(getIntent());
    }

    /** 单例复用（singleTop）：PC 注入通道（port-inject.sh）重复 am start 时经此送达 extras */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyExtras(intent);
    }

    private void applyExtras(Intent it) {
        if (it != null && it.hasExtra("audioEnabled")) {
            // 【4A-1 2026-12-10】音频通路开关（am start --ez audioEnabled true 注入）——
            // 持久化 prefs，下次 server 拉起生效（doc/41 4A-1 开关默认关）
            boolean on = it.getBooleanExtra("audioEnabled", false);
            prefs.edit().putBoolean("audioEnabled", on).apply();
            log(on ? "✓ 音频通路已开启（下次拉起生效）" : "音频通路已关闭");
            Diag.event("host", "audioEnabled=" + on + "（am 注入）");
        }
        if (it != null && it.getStringExtra("cmd") != null) {
            String ip = it.getStringExtra("ip");
            String cp = it.getStringExtra("connPort");
            String pp = it.getStringExtra("pairPort");
            String code = it.getStringExtra("code");
            String rip = it.getStringExtra("receiverIp");
            if (ip != null) {
                ipInput.setText(ip);
            }
            if (cp != null) {
                connPort.setText(cp);
            }
            if (pp != null) {
                pairPort.setText(pp);
            }
            if (code != null) {
                codeInput.setText(code);
                // 【4B-3 交互】配对注入到达 = 需要配对 → 自动显示配对输入框
                ipInput.setVisibility(View.VISIBLE);
                pairPort.setVisibility(View.VISIBLE);
                codeInput.setVisibility(View.VISIBLE);
            }
            if (rip != null) {
                receiverIp.setText(rip);
            }
            final String cmd = it.getStringExtra("cmd");
            dispatchCmd(cmd);
        }
    }

    private void dispatchCmd(String cmd) {
        switch (cmd) {
            case "keys":
                try {
                    stepKeys();
                } catch (Exception e) {
                    log("✗ 密钥: " + e);
                }
                break;
            case "discover":
                stepDiscover();
                break;
            case "pair":
                pairExecutor.execute(() -> {
                    try {
                        stepPair();
                    } catch (Exception e) {
                        log("✗ 配对异常: " + e);
                    }
                });
                break;
            case "connect":
                HostService.connect();
                break;
            case "launch":
                HostService.launch();
                break;
            case "stop":
                HostService.stop();
                break;
            case "auto":
                HostService.startAuto();
                break;
            case "stopauto":
                HostService.stopAuto();
                break;
            default:
                log("未知 cmd: " + cmd);
        }
    }

    /** HostService 转发的 UI 类 PC 命令（静态钩子，Activity 不在前台时忽略并留痕） */
    private static volatile java.util.function.Consumer<String> sUiCommandHandler;
    private static volatile MainActivity sInstance;

    public static void setUiCommandHandler(java.util.function.Consumer<String> h) {
        sUiCommandHandler = h;
    }

    static void dispatchUiCommand(String cmd) {
        MainActivity inst = sInstance;
        if (inst == null) {
            LogServer.broadcast("[PC 命令 " + cmd + " 需要打开 App 界面执行]");
            return;
        }
        inst.runOnUiThread(() -> inst.doDispatchUiCommand(cmd));
    }

    private void doDispatchUiCommand(String cmd) {
        java.util.function.Consumer<String> h = sUiCommandHandler;
        if (h != null) {
            h.accept(cmd);
        } else {
            log("[PC 命令 " + cmd + " 需要打开 App 界面执行]");
        }
    }

    private EditText mkInput(String hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setTextSize(14f);
        return e;
    }

    private void addPrefSync(EditText box, String key) {
        box.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                prefs.edit().putString(key, s.toString().trim()).apply();
            }
        });
    }

    private Button mkButton(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private void log(String line) {
        Diag.event("ui", line); // P15（2026-12-06）：UI 日志落 diag——此前配对尝试在 diag 全不可见
        LogServer.broadcast(line);
        runOnUiThread(() -> {
            logView.append(">" + line + "\n");
            if (logView.length() > 12000) {
                int over = logView.length() - 12000;
                logView.setText(logView.getText().subSequence(over, logView.length()));
            }
        });
    }

    private void renderIdle() {
        stateView.setText("状态: （由前台服务驱动）");
        hudView.setText("连接生命周期由 HostService 持有；UI 关闭不影响投屏");
    }

    private void addGuide(String text, Runnable action) {
        runOnUiThread(() -> {
            Button b = new Button(this);
            b.setText("→ " + text);
            b.setAllCaps(false);
            if (action != null) {
                b.setOnClickListener(v -> action.run());
            }
            guideBox.addView(b);
        });
    }

    // ── 配对（1.4d，需 UI 配对码——保留在本 Activity）──

    private void stepPair() {
        String manualIp = ipInput.getText().toString().trim();
        String manualPort = pairPort.getText().toString().trim();
        String code = codeInput.getText().toString().trim();
        if (code.isEmpty()) {
            log("✗ 请先填入 6 位配对码");
            return;
        }
        // P15（2026-12-06）：端口实时发现重试环——配对端口随 wifi 重连频繁更换（churn），
        // 手输值到点击时极易过期（ECONNREFUSED="请确认弹框已打开"误报根因）。
        // 点"配对"时先扫描发现当前配对端口（手输值兜底），失败自动重扫重试（5 轮 ~40s）。
        new Thread(() -> {
            try {
                AdbKeyManager.AdbCredentials cred = AdbKeyManager.ensure(this);
                for (int attempt = 1; attempt <= 5; attempt++) {
                    final int att = attempt;
                    String hostPort = "";
                    try {
                        String[] scan = com.hchenpan.carplay.host.adb.LocalAdbPortScanner
                                .scanAndClassify(MainActivity.this, cred, 4_000);
                        hostPort = scan[com.hchenpan.carplay.host.adb.LocalAdbPortScanner.PAIRING];
                    } catch (Exception e) {
                        Diag.event("perm", "配对前扫描异常: " + e);
                    }
                    String host;
                    int port;
                    if (!hostPort.isEmpty()) {
                        String[] hpp = hostPort.split(":");
                        host = hpp[0];
                        port = Integer.parseInt(hpp[1]);
                    } else if (!manualPort.isEmpty()) {
                        host = manualIp.isEmpty() ? "127.0.0.1" : manualIp;
                        port = Integer.parseInt(manualPort);
                    } else {
                        log("✗ 第 " + att + "/5 轮未发现配对端口（弹窗未开？）→ 重试");
                        Thread.sleep(2000);
                        continue;
                    }
                    final String fHost = host;
                    final int fPort = port;
                    runOnUiThread(() -> log("配对尝试 " + att + "/5 → " + fHost + ":" + fPort + " …"));
                    try {
                        com.hchenpan.carplay.host.adb.PairingFlow.pairSync(
                                fHost, fPort, code, cred);
                        runOnUiThread(() -> {
                            log("✓ 配对成功！证书已被手机永久信任");
                            Diag.event("perm", "配对成功 " + fHost + ":" + fPort
                                    + "（第 " + att + " 轮）");
                        });
                        // 跳板分流：跳板活跃 → 热点网络上完成 5555 激活链；常规 → connect
                        if (HostService.isJumpHotspotActive()) {
                            log("跳板活跃 → 热点网络上激活 5555…");
                            HostService.triggerJumpActivation();
                        } else {
                            // 【doc/56 指令 3】FSM 模式：投递 PAIRING_DONE 解锁 H_NEED_PAIRING
                            //（非 FSM 模式内部 no-op，随后 connect() 走旧路互不干扰）
                            HostService.notifyPairingDone();
                            HostService.connect();
                        }
                        return;
                    } catch (Exception e) {
                        runOnUiThread(() -> log("✗ 配对尝试 " + att + "/5 失败: "
                                + e.getMessage() + " → 重扫端口重试"));
                    }
                    Thread.sleep(1500);
                }
                log("✗ 配对 5 轮失败——请确认配对码弹窗打开、码正确后重试");
            } catch (InterruptedException ignored) {
            } catch (Exception e) {
                runOnUiThread(() -> log("✗ 配对异常: " + e));
                Diag.event("perm", "stepPair 异常: " + e);
            }
        }, "pair-retry").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 跳板场景：回到前台时自动发现配对端口（配对码弹窗打开期间 pairing.port 才存在，T1）
        if (HostService.isJumpHotspotActive()) {
            autoDiscoverPairingPort();
        }
    }

    // ── extras 联调步骤 ──

    /** 跳板场景配对端口自动填充（Q-A + T1，2026-12-06）：轮询
     *  service.adb.tls.pairing.port（仅系统"配对码配对"弹窗打开期间存在，
     *  AdbPairingThread 退出即清）→ 自动填 ipInput/pairPort，用户只需输入 6 位码点"配对"。
     *  原实现 mDNS 查 _adb-tls-pairing 在热点网络全盲（Q4/Q-C）→ 全部废弃改属性轮询。
     *  专用守护线程轮询（120s 窗口覆盖用户开弹窗动作），不占 pairExecutor（防阻塞配对动作）。 */
    private void autoDiscoverPairingPort() {
        Network jumpNet = HostService.getJumpNetwork();
        if (jumpNet == null) {
            return;
        }
        log("[跳板] 配对端口自动填充（Q-A）：请在手机打开 无线调试→使用配对码配对设备…");
        Diag.event("perm", "Q-A 配对端口轮询启动（120s 窗口，等待配对码弹窗）");
        Thread t = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 120_000;
            while (System.currentTimeMillis() < deadline && !isFinishing()) {
                int pp = com.hchenpan.carplay.host.adb.SysProps.pairingPort();
                // Q-A 兜底（Urovo ROM 属性拒读）：连续扫描（2s 间隔）——wifi 链路不稳时
                // 监听生死窗口与扫描窗口易错开（15:42-15:55 实测 15s 间隔全盲），
                // 密集采样提高与"监听存活窗口"重叠的概率
                if (pp <= 0) {
                    try {
                        String[] scan = com.hchenpan.carplay.host.adb.LocalAdbPortScanner
                                .scanAndClassify(MainActivity.this, AdbKeyManager.ensure(MainActivity.this), 4_000);
                        String pairHit = scan[com.hchenpan.carplay.host.adb.LocalAdbPortScanner.PAIRING];
                        if (!pairHit.isEmpty()) {
                            String[] hpp = pairHit.split(":");
                            final String ip = hpp[0];
                            final int port = Integer.parseInt(hpp[1]);
                            runOnUiThread(() -> {
                                ipInput.setText(ip);
                                pairPort.setText(String.valueOf(port));
                                log("✓ 配对端口自动填入 " + ip + ":" + port
                                        + " → 输入 6 位码点\"配对\"");
                                Diag.event("perm", "Q-A 配对端口自动填充 " + ip + ":" + port);
                            });
                            return;
                        }
                    } catch (Exception e) {
                        Diag.event("perm", "配对端口扫描异常: " + e);
                    }
                }
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (!isFinishing()) {
                runOnUiThread(() -> log("[跳板] 配对端口轮询结束未命中——请确认配对码弹框已打开，或手动填写"));
                Diag.event("perm", "Q-A 配对端口轮询 120s 未命中（弹窗未开或 SELinux 拒读，抓 avc 定性）");
            }
        }, "pair-port-poll");
        t.setDaemon(true);
        t.start();
    }

    /** 本机站点内 IPv4（配对目标地址——与系统配对弹窗显示的 IP 同源；枚举失败回退 127.0.0.1） */
    private static String localSiteIpv4() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    private void stepKeys() throws Exception {
        AdbKeyManager.ensure(this);
        log("✓ 密钥就绪");
    }

    private void stepDiscover() {
        new MdnsAdbDiscovery(this).discover(MdnsAdbDiscovery.TYPE_CONNECT, new MdnsAdbDiscovery.Callback() {
            @Override
            public void onResolved(String host, int port) {
                runOnUiThread(() -> {
                    ipInput.setText(host);
                    connPort.setText(String.valueOf(port));
                });
                log("✓ 发现 " + host + ":" + port);
            }

            @Override
            public void onFailed(String reason) {
                log("✗ 自动发现: " + reason);
            }
        });
    }

    private void loadPrefs() {
        ipInput.setText(prefs.getString("ip", DEF_IP));
        connPort.setText(prefs.getString("connPort", DEF_CONN_PORT));
        pairPort.setText(prefs.getString("pairPort", ""));
        codeInput.setText(prefs.getString("code", ""));
        receiverIp.setText(prefs.getString("receiverIp", DEF_RECEIVER_IP));
    }

    @Override
    protected void onDestroy() {
        sInstance = null;
        HostService.clearUiListener(this);
        if (sUiCommandHandler != null) {
            setUiCommandHandler(null);
        }
        // ⚠ 不关流：连接归 HostService 持有，UI 死亡不中断投屏
        super.onDestroy();
    }
}
