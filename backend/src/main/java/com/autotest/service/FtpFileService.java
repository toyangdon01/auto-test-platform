package com.autotest.service;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPReply;
import org.springframework.stereotype.Service;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 极简 FTP 取文件：只负责「把一个远程路径的字节落到本地一个文件里」。
 *
 * 用 commons-net 而不是 JDK 自带的 ftp:// URL handler：后者的 percent-encoding 按平台默认字符集解码，
 * JDK 17 在中文 Windows 上是 GBK，含中文的目录名会解成乱码后被服务器拒掉（实测 550）。
 * 这里显式把控制连接钉在 UTF-8，中文路径才稳定。
 */
@Slf4j
@Service
public class FtpFileService {

    public static final int DEFAULT_PORT = 21;
    /** 上传口的上限，FTP 沿用同一口径 */
    public static final long MAX_FILE_SIZE = 20L * 1024 * 1024 * 1024;

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration CONTROL_TIMEOUT = Duration.ofSeconds(60);
    /** 数据连接两次收包之间允许的最大间隔，超过就认为链路已经死了 */
    private static final Duration DATA_STALL_TIMEOUT = Duration.ofSeconds(120);
    private static final int PROGRESS_STEP = 256 * 1024 * 1024;

    /**
     * 一个解析完的 FTP 文件目标。path 是相对 FTP 根的绝对路径（以 / 开头），已解过 percent-encoding。
     */
    public record Target(String host, int port, String user, String password, String path, String fileName) {
        /** 默认 record toString 会把密码一起打出来，这里挡住 */
        @Override
        public String toString() {
            return "Target[" + user + "@" + host + ":" + port + path + "]";
        }
    }

    /** 报错文本和日志里不允许出现明文密码 */
    public static String redact(String url) {
        if (url == null) {
            return "";
        }
        return url.replaceFirst("(?i)^(ftp://)[^/@]*@", "$1***@");
    }

    /**
     * 解析 ftp://[user[:pass]@]host[:port]/path。
     * userinfo 取最后一个 @ 之前、第一个 : 处切分，所以密码里带 @ 或 : 都能原样传；
     * 只有路径做 percent-decoding，密码里裸着的 % 不会被吃掉。
     */
    public Target parse(String url, String username, String password) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("FTP 地址不能为空，形如 ftp://user:pass@host:21/data/a.tar.xz");
        }
        String rest = url.trim();
        String lower = rest.toLowerCase();
        if (lower.startsWith("ftps://")) {
            throw new IllegalArgumentException("暂不支持 ftps://（隐式 TLS），先用 ftp:// 明文端口");
        }
        if (!lower.startsWith("ftp://")) {
            throw new IllegalArgumentException("只支持 ftp:// 前缀，收到: " + redact(rest));
        }
        rest = rest.substring(6);

        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        String rawPath = slash < 0 ? "" : rest.substring(slash);
        if (authority.isBlank()) {
            throw new IllegalArgumentException("FTP 地址里没有主机名: " + redact(url));
        }

        String userInfo = null;
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            userInfo = authority.substring(0, at);
            authority = authority.substring(at + 1);
        }

        String host = authority;
        int port = DEFAULT_PORT;
        int colon = authority.lastIndexOf(':');
        if (colon >= 0) {
            host = authority.substring(0, colon);
            try {
                port = Integer.parseInt(authority.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("端口不是数字: " + authority);
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("端口超出范围: " + port);
            }
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("FTP 地址里主机名为空: " + redact(url));
        }

        String path = decodePercent(rawPath);
        if (path.isBlank() || path.equals("/") || path.endsWith("/")) {
            throw new IllegalArgumentException("FTP 地址要指到具体文件（含后缀），不能只到目录: " + redact(url));
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String fileName = path.substring(path.lastIndexOf('/') + 1);

        String user = "anonymous";
        String pass = "anonymous@";
        if (userInfo != null && !userInfo.isBlank()) {
            int upColon = userInfo.indexOf(':');
            user = upColon < 0 ? userInfo : userInfo.substring(0, upColon);
            pass = upColon < 0 ? "" : userInfo.substring(upColon + 1);
        }
        if (username != null && !username.isBlank()) {
            user = username.trim();
            pass = password == null ? "" : password;
        }
        return new Target(host, port, user, pass, path, fileName);
    }

    /**
     * 取回 t.path 写到 dest，返回落盘字节数。
     * 先用 SIZE 拿声明大小做上限与磁盘空间校验，收尾再比对实收字节 —— 资源库后续靠「大小一致」跳过重传，
     * 半截文件一旦入库，之后每个任务都会静默拿到它。
     */
    public long download(Target t, Path dest) throws IOException {
        FTPClient ftp = new FTPClient();
        ftp.setControlEncoding("UTF-8");
        ftp.setConnectTimeout((int) CONNECT_TIMEOUT.toMillis());
        ftp.setDefaultTimeout((int) CONTROL_TIMEOUT.toMillis());
        ftp.setDataTimeout(DATA_STALL_TIMEOUT);

        long declared;
        long received;
        try {
            ftp.connect(t.host(), t.port());
            int greeting = ftp.getReplyCode();
            if (!FTPReply.isPositiveCompletion(greeting)) {
                throw new IOException("FTP 服务器拒绝连接: " + reply(ftp));
            }
            if (!ftp.login(t.user(), t.password())) {
                throw new IOException("FTP 登录失败（用户 " + t.user() + "）: " + reply(ftp));
            }
            ftp.setFileType(FTP.BINARY_FILE_TYPE);
            ftp.enterLocalPassiveMode();

            int slash = t.path().lastIndexOf('/');
            String dir = slash <= 0 ? "/" : t.path().substring(0, slash);
            String name = t.path().substring(slash + 1);
            changeToDirectory(ftp, dir);

            declared = size(ftp, name);
            if (declared == 0) {
                throw new IOException("FTP 上的文件大小为 0: " + t.path());
            }
            if (declared > MAX_FILE_SIZE) {
                throw new IOException("文件超过资源库上限 20GB: " + t.path() + "，实测 " + (declared / 1024 / 1024) + "M");
            }
            checkDiskSpace(dest, declared);

            log.info("FTP 开始取文件 {}:{}{}（{}）", t.host(), t.port(), t.path(),
                    declared > 0 ? declared / 1024 / 1024 + "M" : "大小未知");
            ProgressStream out = new ProgressStream(Files.newOutputStream(dest), declared);
            try (out) {
                if (!ftp.retrieveFile(name, out)) {
                    throw new IOException("FTP 上取不到这个文件: " + t.path() + "（" + reply(ftp) + "）");
                }
                if (!FTPReply.isPositiveCompletion(ftp.getReplyCode())) {
                    throw new IOException("FTP 传输未完成: " + reply(ftp));
                }
            }
            received = out.count();
            if (declared > 0 && received != declared) {
                throw new IOException(String.format("FTP 传输被截断：声明 %,d 字节，只收到 %,d 字节", declared, received));
            }
            log.info("FTP 取文件完成 {}，%,d 字节，均速 {} MB/s", t.fileName(), received,
                    speedMbPerSecond(received, out.elapsedMillis()));
        } finally {
            try {
                if (ftp.isConnected()) {
                    ftp.logout();
                    ftp.disconnect();
                }
            } catch (IOException e) {
                log.debug("FTP 断开异常（忽略）: {}", e.getMessage());
            }
        }
        return received;
    }

    /**
     * 切到目标文件所在目录。
     * 绝对路径失败时再按登录目录的相对路径试一次：vsftpd 这类没 chroot 的服务器，
     * /01.测试资料 指的是文件系统根，而用户在文件管理器里看到的 /data/ftp_share/01.测试资料
     * 和从 FTP 根视角抄下来的 /01.测试资料 都会被人粘进来，两种都得能走通。
     */
    private void changeToDirectory(FTPClient ftp, String dir) throws IOException {
        if (dir == null || dir.isEmpty() || "/".equals(dir)) {
            return;
        }
        if (ftp.changeWorkingDirectory(dir)) {
            return;
        }
        String first = reply(ftp);
        if (dir.startsWith("/") && ftp.changeWorkingDirectory(dir.substring(1))) {
            return;
        }
        throw new IOException("FTP 目录不存在: " + dir + "（" + first + "）");
    }

    private static String reply(FTPClient ftp) {
        String text = ftp.getReplyString();
        return text == null ? "无应答" : text.trim().replace("\r\n", " / ");
    }

    /** SIZE 不是所有服务器都实现，拿不到就返回 -1，后续跳过截断比对 */
    private long size(FTPClient ftp, String path) {
        try {
            String reply = ftp.getSize(path);
            return reply == null ? -1 : Long.parseLong(reply.trim());
        } catch (IOException | NumberFormatException e) {
            log.debug("FTP SIZE 失败: {}", e.getMessage());
            return -1;
        }
    }

    private void checkDiskSpace(Path dest, long declared) throws IOException {
        Path anchor = dest.getParent();
        if (anchor == null || declared <= 0) {
            return;
        }
        Files.createDirectories(anchor);
        long usable = Files.getFileStore(anchor).getUsableSpace();
        long need = declared + (1L << 20);
        if (usable < need) {
            throw new IOException(String.format("平台磁盘剩余 %,d 字节，装不下这个 %,d 字节的文件", usable, declared));
        }
    }

    private static String speedMbPerSecond(long bytes, long millis) {
        if (millis <= 0) {
            return "-";
        }
        return String.format("%.1f", bytes / 1024.0 / 1024.0 * 1000 / millis);
    }

    /** 只把合法的 %XX 解成 UTF-8 字节；不合法的（比如文件名里孤立的 %）原样留着 */
    static String decodePercent(String raw) {
        if (raw == null || raw.indexOf('%') < 0) {
            return raw;
        }
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '%' && i + 2 < raw.length()) {
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    buf.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            // 非转义部分按 UTF-8 写回：直接粘贴的中文在这里已经是正确的 Unicode 码点
            byte[] asUtf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            buf.write(asUtf8, 0, asUtf8.length);
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 计数字节并按 PROGRESS_STEP 打进度，GB 级文件不至于看着像卡死 */
    private static final class ProgressStream extends FilterOutputStream {
        private long written;
        private long nextMark = PROGRESS_STEP;
        private final long declared;
        private final long startedAt = System.currentTimeMillis();

        ProgressStream(OutputStream out, long declared) {
            super(out);
            this.declared = declared;
        }

        long count() {
            return written;
        }

        long elapsedMillis() {
            return System.currentTimeMillis() - startedAt;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            written += len;
            if (written >= nextMark) {
                log.info("FTP 下载进度: {}, %,d / %,d 字节",
                        declared > 0 ? String.format("%.0f%%", written * 100.0 / declared) : "?",
                        written, declared);
                nextMark += PROGRESS_STEP;
            }
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            written++;
        }
    }
}
