/*
 * Dream 桌面（cn.rainynight.dream）
 * Copyright (C) 2026 RainyNight
 *
 * 本程序是自由软件：你可以依据 GNU 通用公共许可证第 2 版
 * 或（按你的选择）任何更新版本重新发布和/或修改它。
 *
 * 本程序按“无担保”发布；详见仓库根目录 LICENSE。
 */
package cn.rainynight.dream;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.StatFs;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 局域网导入服务：给电视一个极简 HTTP 服务，电脑/手机浏览器打开即可上传壁纸。
 *
 * 只有一个页面 + 几个 JSON 接口，不引第三方库：
 *   GET  /                     上传页（来自 assets/www/upload.html）
 *   GET  /api/list             壁纸列表（含当前项）
 *   GET  /api/thumb?name=X     缩略图 JPEG（400px 宽）
 *   POST /api/upload?name=X    原始字节流上传，Content-Length 必填
 *   POST /api/apply?name=X     设为当前壁纸
 *   POST /api/delete?name=X    删除壁纸
 *
 * 只在「远程导入」页面打开时监听，退出页面即关闭，避免长期开端口。
 */
public class RemoteImportServer {

    private static final String TAG = "DSH_LAUNCHER";
    /** 图片上传上限；视频壁纸不限制大小 */
    private static final int MAX_IMAGE_UPLOAD_BYTES = 600 * 1024 * 1024;
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int THUMB_W = 400;
    private static final int THUMB_CACHE_MAX = 48;

    /** 由 LauncherActivity 实现；回调可能来自任意线程 */
    public interface Host {
        /** 当前壁纸文件名列表（按管理页顺序） */
        List<String> wallpaperNames();

        /** 当前正在显示的壁纸文件名，可能为 null */
        String currentWallpaper();

        /** backgrounds_4k 目录 */
        File wallpaperDir();

        /**
         * 打开壁纸数据流：磁盘壁纸返回文件流，内置壁纸返回 assets 流；
         * 名字不存在时返回 null。缩略图接口用它兼容没有实体文件的内置壁纸。
         */
        InputStream openWallpaperStream(String name) throws IOException;

        /** 是否为 APK 内置壁纸（没有实体文件，不能删除） */
        boolean isBuiltinWallpaper(String name);

        /** 把 length 字节的流保存为壁纸；失败返回 null，内容重复时 duplicate=true */
        SaveResult saveWallpaper(String fileName, InputStream in, long length) throws IOException;

        boolean applyWallpaper(String name);

        boolean deleteWallpaper(String name);

        /** 动态壁纸文件名列表 */
        List<String> videoNames();

        /** 当前动态壁纸，可能为 null */
        String currentVideo();

        /** backgrounds_video 目录 */
        File videoDir();

        /** 保存视频壁纸；失败返回 null，内容重复时 duplicate=true */
        SaveResult saveVideo(String fileName, InputStream in, long length) throws IOException;

        boolean applyVideo(String name);

        boolean deleteVideo(String name);

        void onRemoteEvent(String message);

        /** 远程上传开始：宿主可暂停视频壁纸，避免大文件写入拖死解码器 */
        void beginTransfer();

        /** 远程上传结束（成功或失败都会调用） */
        void endTransfer();
    }

    /** 保存结果：name 为最终（或已存在的同名）文件，duplicate 表示内容已存在、本次被忽略 */
    public static final class SaveResult {
        public final String name;
        public final boolean duplicate;

        public SaveResult(String name, boolean duplicate) {
            this.name = name;
            this.duplicate = duplicate;
        }
    }

    private final Host host;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, byte[]> thumbCache =
            Collections.synchronizedMap(new LinkedHashMap<String, byte[]>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > THUMB_CACHE_MAX;
                }
            });
    /** 视频取帧串行化：本机硬解码器并发初始化会失败 */
    private static final Object VIDEO_THUMB_LOCK = new Object();

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private int port = -1;

    public RemoteImportServer(Host host) {
        this.host = host;
    }

    public boolean isRunning() {
        return running.get();
    }

    public int getPort() {
        return port;
    }

    /** 依次尝试 preferredPort..preferredPort+9，全部失败返回 false */
    public boolean start(int preferredPort) {
        if (running.get()) {
            return true;
        }
        for (int p = preferredPort; p < preferredPort + 10; p++) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress("0.0.0.0", p));
            } catch (IOException e) {
                closeQuietly(ss);
                continue;
            }
            serverSocket = ss;
            port = p;
            running.set(true);
            acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop();
                }
            }, "wallpaper-http");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "remote import server listening on " + p);
            return true;
        }
        return false;
    }

    public void stop() {
        running.set(false);
        closeQuietly(serverSocket);
        serverSocket = null;
        Thread t = acceptThread;
        acceptThread = null;
        if (t != null) {
            t.interrupt();
        }
        thumbCache.clear();
        Log.i(TAG, "remote import server stopped");
    }

    // ---------- 连接循环 ----------

    private void acceptLoop() {
        while (running.get()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                if (running.get()) {
                    Log.w(TAG, "accept failed", e);
                }
                return;
            }
            final Socket s = socket;
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        s.setSoTimeout(30000);
                        handle(s);
                    } catch (Throwable t) {
                        Log.w(TAG, "request failed", t);
                    } finally {
                        closeQuietly(s);
                    }
                }
            }, "wallpaper-http-conn");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void handle(Socket socket) throws IOException {
        InputStream rawIn = new BufferedInputStream(socket.getInputStream(), 32 * 1024);
        OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);

        byte[] headerBytes = readHeader(rawIn);
        if (headerBytes == null) {
            return;
        }
        String header = new String(headerBytes, "UTF-8");
        String[] lines = header.split("\r\n");
        if (lines.length == 0) {
            return;
        }
        String[] requestLine = lines[0].split(" ");
        if (requestLine.length < 2) {
            writeJson(out, 400, "{\"ok\":false,\"error\":\"bad request\"}");
            return;
        }
        String method = requestLine[0].toUpperCase();
        String target = requestLine[1];

        long contentLength = -1;
        boolean chunked = false;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = lines[i].substring(0, colon).trim().toLowerCase();
            String value = lines[i].substring(colon + 1).trim();
            if ("content-length".equals(key)) {
                try {
                    contentLength = Long.parseLong(value);
                } catch (NumberFormatException ignored) {
                }
            } else if ("transfer-encoding".equals(key) && value.toLowerCase().contains("chunked")) {
                chunked = true;
            }
        }

        String path = target;
        String query = null;
        int q = target.indexOf('?');
        if (q >= 0) {
            path = target.substring(0, q);
            query = target.substring(q + 1);
        }
        if (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }

        Log.i(TAG, "remote " + method + " " + path + (query == null ? "" : "?" + query));

        if ("GET".equals(method) && "/".equals(path)) {
            servePage(out);
        } else if ("GET".equals(method) && "/api/list".equals(path)) {
            serveList(out);
        } else if ("GET".equals(method) && "/api/thumb".equals(path)) {
            serveThumb(out, param(query, "name"), isVideoType(param(query, "type")));
        } else if ("POST".equals(method) && "/api/upload".equals(path)) {
            serveUpload(socket, rawIn, out, param(query, "name"),
                    isVideoType(param(query, "type")), contentLength, chunked);
        } else if ("POST".equals(method) && "/api/apply".equals(path)) {
            serveApply(out, param(query, "name"), isVideoType(param(query, "type")));
        } else if ("POST".equals(method) && "/api/delete".equals(path)) {
            serveDelete(out, param(query, "name"), isVideoType(param(query, "type")));
        } else {
            writeJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
        }
        out.flush();
    }

    /** 读到空行为止，返回头部原始字节（不含结束的 CRLFCRLF） */
    private byte[] readHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        int matched = 0;
        int b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (b == '\r' && (matched == 0 || matched == 2)) {
                matched++;
            } else if (b == '\n' && (matched == 1 || matched == 3)) {
                matched++;
                if (matched == 4) {
                    byte[] all = buf.toByteArray();
                    byte[] trimmed = new byte[all.length - 4];
                    System.arraycopy(all, 0, trimmed, 0, trimmed.length);
                    return trimmed;
                }
            } else {
                matched = b == '\r' ? 1 : 0;
            }
            if (buf.size() > MAX_HEADER_BYTES) {
                return null;
            }
        }
        return null;
    }

    // ---------- 各路由实现 ----------

    /** 由 Activity 注入，用来读 assets/www/upload.html */
    public interface AssetOpener {
        InputStream open(String assetName) throws IOException;
    }

    private AssetOpener assetOpener;

    public void setAssetOpener(AssetOpener opener) {
        this.assetOpener = opener;
    }

    private void servePage(OutputStream out) throws IOException {
        InputStream in = null;
        try {
            in = assetOpener == null ? null : assetOpener.open("www/upload.html");
            if (in == null) {
                writeJson(out, 500, "{\"ok\":false,\"error\":\"upload.html missing\"}");
                return;
            }
            byte[] body = readAll(in);
            writeResponse(out, 200, "text/html; charset=utf-8", body);
            host.onRemoteEvent("浏览器已连接 " + host.wallpaperNames().size() + " 张壁纸");
        } finally {
            closeQuietly(in);
        }
    }

    private void serveList(OutputStream out) throws IOException {
        List<String> names = host.wallpaperNames();
        List<String> videos = host.videoNames();
        String current = host.currentWallpaper();
        String currentVideo = host.currentVideo();
        File dir = host.wallpaperDir();
        File vdir = host.videoDir();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"ok\":true,\"current\":").append(jsonString(current))
                .append(",\"currentVideo\":").append(jsonString(currentVideo))
                .append(",\"items\":[");
        boolean first = true;
        for (String name : names) {
            if (name == null) {
                continue;
            }
            File f = new File(dir, name);
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(itemJson(name, "image", f, name.equals(current),
                    host.isBuiltinWallpaper(name)));
        }
        for (String name : videos) {
            if (name == null) {
                continue;
            }
            File f = new File(vdir, name);
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(itemJson(name, "video", f, name.equals(currentVideo), false));
        }
        sb.append("],\"storage\":").append(storageJson(dir)).append('}');
        writeResponse(out, 200, "application/json; charset=utf-8", sb.toString().getBytes("UTF-8"));
    }

    /** 壁纸所在分区的可用/总空间（字节）；读不到时返回 null，前端就不显示这一项 */
    private static String storageJson(File dir) {
        long total = 0L;
        long available = 0L;
        File probe = dir;
        while (probe != null && !probe.exists()) {
            probe = probe.getParentFile();
        }
        try {
            StatFs fs = new StatFs(probe != null ? probe.getAbsolutePath() : "/data");
            total = fs.getTotalBytes();
            available = fs.getAvailableBytes();
        } catch (Throwable t) {
            Log.w(TAG, "read storage failed", t);
        }
        if (total <= 0L) {
            return "null";
        }
        return "{\"total\":" + total + ",\"available\":" + available + "}";
    }

    private static String itemJson(String name, String type, File f, boolean current,
            boolean builtin) {
        return "{\"name\":" + jsonString(name)
                + ",\"type\":\"" + type + "\""
                + ",\"size\":" + f.length()
                + ",\"mtime\":" + f.lastModified()
                + ",\"current\":" + current
                + ",\"builtin\":" + builtin
                + "}";
    }

    private static boolean isVideoType(String type) {
        return "video".equals(type);
    }

    private void serveThumb(OutputStream out, String name, boolean video) throws IOException {
        if (!isSafeName(name)) {
            writeJson(out, 400, "{\"ok\":false,\"error\":\"bad name\"}");
            return;
        }
        File file = new File(video ? host.videoDir() : host.wallpaperDir(), name);
        if (!file.isFile()) {
            if (!video) {
                // 内置壁纸不在磁盘上：从 assets 流生成缩略图
                serveBuiltinThumb(out, name);
                return;
            }
            writeJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
            return;
        }
        String key = (video ? "v:" : "i:") + name + "@" + file.lastModified()
                + "#" + file.length();
        byte[] cached = thumbCache.get(key);
        if (cached == null) {
            cached = video ? buildVideoThumb(file) : buildThumb(file);
            if (cached == null) {
                writeJson(out, 415, "{\"ok\":false,\"error\":\"decode failed\"}");
                return;
            }
            thumbCache.put(key, cached);
        }
        writeThumb(out, cached);
    }

    /** 缩略图内容由文件名 + 修改时间决定，允许浏览器缓存一天，避免每次重排都重新下载 */
    private void writeThumb(OutputStream out, byte[] body) throws IOException {
        StringBuilder head = new StringBuilder(160);
        head.append("HTTP/1.1 200 OK\r\n")
                .append("Content-Type: image/jpeg\r\n")
                .append("Content-Length: ").append(body.length).append("\r\n")
                .append("Cache-Control: private, max-age=86400\r\n")
                .append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private byte[] buildVideoThumb(File file) {
        // 本机的硬解码器资源有限，并发取帧会初始化失败，串行处理
        synchronized (VIDEO_THUMB_LOCK) {
            byte[] result = buildVideoThumbInner(file);
            if (result == null) {
                // 偶发的解码器初始化失败，稍后重试一次
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                result = buildVideoThumbInner(file);
            }
            return result;
        }
    }

    private byte[] buildVideoThumbInner(File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            // 4K 视频直接 getFrameAtTime 在本机会解码失败（返回 null），
            // 先用 getScaledFrameAtTime 按缩略图尺寸解码，失败再退回原尺寸。
            Bitmap frame = null;
            try {
                int h = Math.max(1, Math.round(THUMB_W * 9f / 16f));
                frame = retriever.getScaledFrameAtTime(1_000_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB_W, h);
            } catch (Throwable ignored) {
            }
            if (frame == null) {
                frame = retriever.getFrameAtTime(1_000_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) {
                frame = retriever.getFrameAtTime(0L,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) {
                // 4K H.264 用 MediaMetadataRetriever 取不到帧，退回 MediaCodec 解一帧
                frame = BackgroundImageLoader.decodeVideoFrameWithCodec(
                        file.getAbsolutePath(), THUMB_W);
            }
            if (frame == null) {
                Log.w(TAG, "video thumbnail decode failed for " + file.getName());
                return null;
            }
            int w = THUMB_W;
            int h = Math.max(1, Math.round(frame.getHeight() * (THUMB_W / (float) frame.getWidth())));
            Bitmap scaled = Bitmap.createScaledBitmap(frame, w, h, true);
            if (scaled != frame) {
                frame.recycle();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            scaled.recycle();
            return bos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "video thumbnail failed for " + file.getName(), t);
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 内置壁纸缩略图：内容随 APK 固定，按名字缓存一次即可 */
    private void serveBuiltinThumb(OutputStream out, String name) throws IOException {
        String key = "builtin:" + name;
        byte[] cached = thumbCache.get(key);
        if (cached == null) {
            InputStream in = host.openWallpaperStream(name);
            if (in == null) {
                writeJson(out, 404, "{\"ok\":false,\"error\":\"not found\"}");
                return;
            }
            try {
                cached = buildThumb(in);
            } finally {
                closeQuietly(in);
            }
            if (cached == null) {
                writeJson(out, 415, "{\"ok\":false,\"error\":\"decode failed\"}");
                return;
            }
            thumbCache.put(key, cached);
        }
        writeThumb(out, cached);
    }

    private byte[] buildThumb(InputStream in) {
        try {
            Bitmap bmp = BitmapFactory.decodeStream(in);
            if (bmp == null) {
                return null;
            }
            int w = THUMB_W;
            int h = Math.max(1, Math.round(bmp.getHeight() * (THUMB_W / (float) bmp.getWidth())));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, w, h, true);
            if (scaled != bmp) {
                bmp.recycle();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            scaled.recycle();
            return bos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "builtin thumbnail failed", t);
            return null;
        }
    }

    private byte[] buildThumb(File file) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= THUMB_W) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap bmp = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
            if (bmp == null) {
                return null;
            }
            int w = THUMB_W;
            int h = Math.max(1, Math.round(bmp.getHeight() * (THUMB_W / (float) bmp.getWidth())));
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, w, h, true);
            if (scaled != bmp) {
                bmp.recycle();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            scaled.recycle();
            return bos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "thumbnail failed for " + file.getName(), t);
            return null;
        }
    }

    private void serveUpload(Socket socket, InputStream in, OutputStream out,
                            String name, boolean video, long contentLength,
                            boolean chunked) throws IOException {
        if (!isSafeName(name)) {
            writeJson(out, 400, "{\"ok\":false,\"error\":\"bad name\"}");
            return;
        }
        if (chunked || contentLength <= 0) {
            writeJson(out, 411, "{\"ok\":false,\"error\":\"content-length required\"}");
            return;
        }
        if (!video && contentLength > MAX_IMAGE_UPLOAD_BYTES) {
            writeJson(out, 413, "{\"ok\":false,\"error\":\"too large\"}");
            return;
        }
        SaveResult saved;
        host.beginTransfer();
        try {
            saved = video
                    ? host.saveVideo(name, new LimitedInputStream(in, contentLength), contentLength)
                    : host.saveWallpaper(name, new LimitedInputStream(in, contentLength), contentLength);
        } finally {
            host.endTransfer();
        }
        if (saved == null) {
            writeJson(out, 415, video
                    ? "{\"ok\":false,\"error\":\"not a valid video\"}"
                    : "{\"ok\":false,\"error\":\"not a valid image\"}");
            return;
        }
        if (saved.duplicate) {
            Log.i(TAG, "remote upload duplicated, ignored: " + saved.name);
            host.onRemoteEvent("壁纸已存在，已忽略 " + saved.name);
            writeJson(out, 200, "{\"ok\":true,\"duplicate\":true,\"name\":"
                    + jsonString(saved.name) + "}");
            return;
        }
        Log.i(TAG, "remote upload saved " + saved.name);
        host.onRemoteEvent("已上传 " + saved.name);
        writeJson(out, 200, "{\"ok\":true,\"name\":" + jsonString(saved.name) + "}");
    }

    private void serveApply(OutputStream out, String name, boolean video) throws IOException {
        if (!isSafeName(name)) {
            writeJson(out, 400, "{\"ok\":false,\"error\":\"bad name\"}");
            return;
        }
        boolean ok = video ? host.applyVideo(name) : host.applyWallpaper(name);
        if (ok) {
            host.onRemoteEvent((video ? "已切换动态壁纸 " : "已切换壁纸 ") + name);
        }
        writeJson(out, ok ? 200 : 404, ok
                ? "{\"ok\":true}"
                : "{\"ok\":false,\"error\":\"not found\"}");
    }

    private void serveDelete(OutputStream out, String name, boolean video) throws IOException {
        if (!isSafeName(name)) {
            writeJson(out, 400, "{\"ok\":false,\"error\":\"bad name\"}");
            return;
        }
        // 当前壁纸允许删除：Host 会先自动切到相邻壁纸（删空时回退内置壁纸）
        boolean ok = video ? host.deleteVideo(name) : host.deleteWallpaper(name);
        if (ok) {
            host.onRemoteEvent("已删除 " + name);
            thumbCache.clear();
        }
        writeJson(out, ok ? 200 : 404, ok
                ? "{\"ok\":true}"
                : "{\"ok\":false,\"error\":\"delete failed\"}");
    }

    // ---------- 工具 ----------

    private static String param(String query, String key) {
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (!key.equals(k)) {
                continue;
            }
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                return URLDecoder.decode(v, "UTF-8");
            } catch (UnsupportedEncodingException e) {
                return v;
            }
        }
        return null;
    }

    /** 只允许纯文件名，禁止路径穿越 */
    static boolean isSafeName(String name) {
        if (name == null || name.isEmpty() || name.length() > 200) {
            return false;
        }
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            return false;
        }
        String lower = name.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".png") || lower.endsWith(".webp")) {
            return true;
        }
        return lower.endsWith(".mp4") || lower.endsWith(".mkv")
                || lower.endsWith(".webm") || lower.endsWith(".mov")
                || lower.endsWith(".m4v") || lower.endsWith(".ts");
    }

    static String jsonString(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private void writeJson(OutputStream out, int status, String json) throws IOException {
        writeResponse(out, status, "application/json; charset=utf-8", json.getBytes("UTF-8"));
    }

    private void writeResponse(OutputStream out, int status, String contentType, byte[] body)
            throws IOException {
        StringBuilder head = new StringBuilder(192);
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Content-Length: ").append(body.length).append("\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200:
                return "OK";
            case 400:
                return "Bad Request";
            case 404:
                return "Not Found";
            case 411:
                return "Length Required";
            case 413:
                return "Payload Too Large";
            case 415:
                return "Unsupported Media Type";
            case 500:
                return "Internal Server Error";
            default:
                return "OK";
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[32 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeQuietly(ServerSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 包装上传流，保证正好读 length 字节，避免把后续连接数据读进来 */
    private static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        LimitedInputStream(InputStream in, long length) {
            this.in = in;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = in.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int want = (int) Math.min(len, remaining);
            int n = in.read(buf, off, want);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }
}
