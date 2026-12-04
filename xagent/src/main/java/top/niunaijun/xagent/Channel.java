package top.niunaijun.xagent;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * agent 与 guest 进程之间的控制通道。
 *
 * <h3>为什么用 adb forward</h3>
 * 办公网络通常是受限网络：WiFi ADB、出站端口、甚至局域网互访都可能被封。
 * {@code adb forward} 走的是 USB 上的 adb daemon，完全不依赖网络：
 * <pre>
 *   agent(PC) → localhost:18777 ──adb server──USB──→ device 127.0.0.1:18777
 *                                                                 ↓
 *                                                      guest 进程内 ServerSocket
 * </pre>
 * 关键点是 <b>ServerSocket 必须开在 guest 进程内</b>：只有这样才能直接触达进程内的
 * 对象和方法。宿主侧转发会多一次 IPC，而且拿不到 {@code thisObject}，B1 就做不了。
 *
 * <h3>为什么绑 127.0.0.1</h3>
 * {@code adb forward} 本来就是连设备的本地回环。绑 {@code 0.0.0.0} 只会让同网段的
 * 其他设备也能连进来，没有任何收益。
 *
 * <h3>协议</h3>
 * 行分隔 JSON（NDJSON），一行一个报文，便于用 {@code nc} 手工调试：
 * <pre>
 *   → {"id":1,"cmd":"ping"}
 *   ← {"id":1,"ok":true,"data":{"pong":true}}
 *   ← {"push":true,"event":{...}}          // 主动推送的观测事件
 * </pre>
 *
 * <h3>为什么 socket 不受 IO 重定向影响</h3>
 * 容器的重定向拦的是 {@code java.io.UnixFileSystem} 的文件路径（见
 * {@code Bcore/src/main/cpp/IO.cpp}），socket 走 {@code SocketImpl}，不经过那里。
 * 所以 guest 内可以正常监听回环端口。
 */
final class Channel {

    private static final AtomicInteger sClientIds = new AtomicInteger();
    private static final List<Client> sClients = new CopyOnWriteArrayList<>();
    private static volatile ServerSocket sServer;
    private static volatile boolean sStarted;
    private static volatile CommandHandler sHandler;

    private Channel() {
    }

    interface CommandHandler {
        JSONObject handle(String cmd, JSONObject args) throws Exception;
    }

    static void setHandler(CommandHandler handler) {
        sHandler = handler;
    }

    static synchronized void start(int port) {
        if (sStarted) {
            return;
        }
        sStarted = true;
        Thread t = new Thread(() -> serve(port), "xagent-channel");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 启动控制通道，带端口回退。
     *
     * <p>一个应用通常有多个进程（主进程、push、插件进程…），每个都会加载模块，
     * 而它们看到的 {@code 127.0.0.1:port} 是同一个设备的回环栈 —— 第一个绑上之后
     * 其余全部 {@code EADDRINUSE}。这不是错误，是预期行为：
     * <b>只有主进程需要通道</b>，其他进程只需要观测（写日志/ring）。
     *
     * <p>但"哪个进程先起来"是不确定的，所以这里做的是：绑定失败时按
     * +1 递增试探，最多试 {@link #PORT_RETRIES} 次。成功绑定的那个进程
     * 通过日志公布自己的端口，agent 侧连上后可用 {@code info} 确认是谁。
     *
     * <p>不在这里直接放弃，是因为主进程可能不是第一个启动的：
     * 如果 push 进程先绑了 18777，主进程就得用 18778，否则通道会绑到一个
     * 没有业务代码的进程上，反而更糟。
     */
    static synchronized void startWithFallback(int port) {
        if (sStarted) {
            return;
        }
        sStarted = true;
        Thread t = new Thread(() -> {
            for (int i = 0; i < PORT_RETRIES; i++) {
                int candidate = port + i;
                if (serve(candidate)) {
                    return;
                }
            }
            Logs.i("[channel] no free port in [" + port + ", "
                    + (port + PORT_RETRIES - 1) + "]; channel disabled for this process");
        }, "xagent-channel");
        t.setDaemon(true);
        t.start();
    }

    private static final int PORT_RETRIES = 4;

    /**
     * @return 是否成功建立监听（false 表示端口被占用，调用方应换一个）
     */
    private static boolean serve(int port) {
        ServerSocket server = null;
        try {
            server = new ServerSocket();
            // 必须 setReuseAddress 在 bind 之前，否则进程重启后会因 TIME_WAIT 绑定失败
            server.setReuseAddress(true);
            server.bind(new java.net.InetSocketAddress(
                    InetAddress.getByName("127.0.0.1"), port), 8);
            sServer = server;
            Logs.i("[channel] listening on 127.0.0.1:" + port
                    + "  (adb forward tcp:" + port + " tcp:" + port + ")"
                    + "  pid=" + android.os.Process.myPid());
        } catch (java.net.BindException e) {
            // 端口被（多半是同应用的另一个进程）占用：不是错误，换下一个
            try {
                if (server != null) {
                    server.close();
                }
            } catch (Throwable ignored) {
            }
            return false;
        } catch (Throwable t) {
            Logs.e("[channel] cannot bind 127.0.0.1:" + port, t);
            failed();
            return false;
        }
        loop(server);
        return true;
    }

    private static void failed() {
        sStarted = false;
    }

    private static void loop(ServerSocket server) {
        while (sStarted && !server.isClosed()) {
            try {
                Socket socket = server.accept();
                Client client = new Client(socket, sClientIds.incrementAndGet());
                sClients.add(client);
                client.start();
            } catch (Throwable t) {
                if (!sStarted) {
                    break;
                }
                Logs.e("[channel] accept failed", t);
            }
        }
    }

    /** 把一条事件推给所有已连接的 agent 客户端。没有订阅者时立即返回。 */
    static void publish(Event event) {
        if (sClients.isEmpty() || event == null) {
            return;
        }
        JSONObject wrapper = new JSONObject();
        try {
            wrapper.put("push", true);
            wrapper.put("event", event.toJson());
        } catch (Throwable t) {
            return;
        }
        String line = wrapper.toString();
        for (Client c : sClients) {
            c.send(line);
        }
    }

    static int clientCount() {
        return sClients.size();
    }

    static final class Client extends Thread {
        private final Socket socket;
        private final int id;
        private Writer writer;

        Client(Socket socket, int id) {
            super("xagent-client-" + id);
            this.socket = socket;
            this.id = id;
            setDaemon(true);
        }

        @Override
        public void run() {
            BufferedReader reader = null;
            try {
                socket.setTcpNoDelay(true);
                writer = new OutputStreamWriter(socket.getOutputStream(), Charset.forName("UTF-8"));
                reader = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), Charset.forName("UTF-8")));
                Logs.i("[channel] client #" + id + " connected");

                String line;
                while ((line = reader.readLine()) != null) {
                    handleLine(line);
                }
            } catch (Throwable t) {
                // 客户端断开是常态（agent 重启、adb forward 重建），不当作错误
                Logs.i("[channel] client #" + id + " closed: " + t.getClass().getSimpleName());
            } finally {
                sClients.remove(this);
                closeQuietly(reader);
                try {
                    socket.close();
                } catch (Throwable ignored) {
                }
            }
        }

        private void handleLine(String line) {
            if (line.trim().isEmpty()) {
                return;
            }
            JSONObject reply = new JSONObject();
            int requestId = -1;
            try {
                JSONObject req = new JSONObject(line);
                requestId = req.optInt("id", -1);
                String cmd = req.optString("cmd", "");
                JSONObject args = req.optJSONObject("args");
                reply.put("id", requestId);

                CommandHandler handler = sHandler;
                if (handler == null) {
                    reply.put("ok", false);
                    reply.put("error", "handler not ready");
                } else {
                    long start = System.currentTimeMillis();
                    JSONObject data = handler.handle(cmd, args == null ? new JSONObject() : args);
                    reply.put("ok", true);
                    reply.put("data", data == null ? new JSONObject() : data);
                    reply.put("elapsedMs", System.currentTimeMillis() - start);
                }
            } catch (Throwable t) {
                try {
                    reply.put("id", requestId);
                    reply.put("ok", false);
                    reply.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                } catch (Throwable ignored) {
                }
            }
            send(reply.toString());
        }

        void send(String line) {
            Writer w = writer;
            if (w == null) {
                return;
            }
            // 单行报文可能超过 4KB，这没问题：这里是 socket 而不是 logcat
            synchronized (this) {
                try {
                    w.write(line);
                    w.write('\n');
                    w.flush();
                } catch (Throwable t) {
                    // 写失败说明对端已断，让读循环自己退出即可
                }
            }
        }

        private static void closeQuietly(BufferedReader reader) {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
