package com.ai.agy;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 最小 tar 解析器（GNU + POSIX ustar）。
 *
 * 为什么自己写而不是用 Commons Compress：
 *   Commons Compress 会带进十几个类、APK 体积 +300KB，而我们只需要
 *   「把 rootfs.tar.gz 解开」这一件事。自己写还能精确处理 GNU 长文件名
 *   和路径穿越防护。
 *
 * 状态机三段：
 *   1. 攒满 512 字节 header
 *   2. 按 header 里的 size 把文件内容写出去
 *   3. 跳过 size 到 512 对齐的补位字节
 */
public final class TarExtractor {

    private static final int BLOCK = 512;

    /** 当前处理到哪一步。用常量而不是 enum，省一次类加载。 */
    private static final int S_HEADER = 0;
    private static final int S_DATA = 1;
    private static final int S_PAD = 2;
    private static final int S_LONGNAME = 3;

    private final File dest;
    private final byte[] header = new byte[BLOCK];
    private int hoff = 0;
    private int state = S_HEADER;

    /** 当前正在写的文件。 */
    private OutputStream cur;
    /** 当前条目还剩多少字节。 */
    private long remain;
    /** 当前条目内容总长（算补位用）。 */
    private long curSize;
    /** 到 512 对齐还要跳过多少字节。 */
    private long padSkip;
    /** 当前正在写的文件（chmod 要用）。 */
    private File curFile;
    /** 当前条目的权限位（tar header 里的 mode）。 */
    private int curMode = 0644;
    /** 目录要等全部内容写完再 chmod，否则 555 的目录写不进子项。 */
    private final java.util.ArrayList<Object[]> dirModes = new java.util.ArrayList<>();
    /** GNU 长文件名缓冲。 */
    private ByteArrayOutputStream longBuf;
    /** 下一个 header 要用的长文件名。 */
    private String pendingLongName;
    /** 收到全零块 = 归档结束。 */
    private boolean ended;

    public TarExtractor(File dest) {
        this.dest = dest;
    }

    public void write(byte[] buf, int off, int len) throws IOException {
        while (len > 0 && !ended) {
            switch (state) {
                case S_DATA: {
                    int n = (int) Math.min(len, remain);
                    cur.write(buf, off, n);
                    off += n; len -= n; remain -= n;
                    if (remain == 0) {
                        cur.close();
                        cur = null;
                        chmod(curFile, curMode);
                        curFile = null;
                        long r = curSize % BLOCK;
                        padSkip = (r == 0) ? 0 : (BLOCK - r);
                        state = S_PAD;
                    }
                    break;
                }
                case S_LONGNAME: {
                    int n = (int) Math.min(len, remain);
                    longBuf.write(buf, off, n);
                    off += n; len -= n; remain -= n;
                    if (remain == 0) {
                        String s = new String(longBuf.toByteArray(), StandardCharsets.UTF_8);
                        int z = s.indexOf(0);
                        if (z >= 0) s = s.substring(0, z);
                        pendingLongName = s.trim();
                        longBuf = null;
                        long r = curSize % BLOCK;
                        padSkip = (r == 0) ? 0 : (BLOCK - r);
                        state = S_PAD;
                    }
                    break;
                }
                case S_PAD: {
                    int n = (int) Math.min(len, padSkip);
                    padSkip -= n;
                    off += n; len -= n;
                    if (padSkip == 0) state = S_HEADER;
                    break;
                }
                default: { // S_HEADER
                    int n = Math.min(len, BLOCK - hoff);
                    System.arraycopy(buf, off, header, hoff, n);
                    hoff += n; off += n; len -= n;
                    if (hoff == BLOCK) {
                        hoff = 0;
                        handleHeader();
                    }
                    break;
                }
            }
        }
    }

    private void handleHeader() throws IOException {
        if (isZero(header)) {
            ended = true;
            return;
        }

        String name = str(header, 0, 100);
        String prefix = str(header, 345, 155);
        if (!prefix.isEmpty()) name = prefix + "/" + name;
        long size = oct(header, 124, 12);
        // tar header 的 mode 在 offset 100、长度 8（八进制）。
        // 不认这个字段的话所有文件都按 Java 默认 600 落地：
        // usr/lib/.../ld-linux-aarch64.so.1 变 600，proot execve 直接
        // "Permission denied"，表现就是 AgyService 里那句 "agy 已退出（1）"。
        curMode = (int) (oct(header, 100, 8) & 07777);
        if (curMode == 0) curMode = 0644;
        char type = (char) (header[156] & 0xff);
        if (type == 0) type = 48;

        if (type == 76) {           // L: GNU 长文件名
            longBuf = new ByteArrayOutputStream((int) Math.max(16, size));
            remain = size;
            curSize = size;
            state = S_LONGNAME;
            return;
        }
        if (type == 120 || type == 103) {  // x/g: pax 扩展头，跳过
            beginSkip(size);
            return;
        }

        if (pendingLongName != null && !pendingLongName.isEmpty()) {
            name = pendingLongName;
            pendingLongName = null;
        }

        File target = safeResolve(name);

        if (type == 53) {           // 5: 目录
            target.mkdirs();
            // 先给 755 保证能写子项，真正的 mode 留到 finish() 倒序应用
            chmod(target, 0755);
            dirModes.add(new Object[]{target, Integer.valueOf(curMode | 0700)});
            beginSkip(0);
            return;
        }
        // Debian bookworm 是 usrmerge：/bin -> usr/bin、/lib -> usr/lib 全是软链接。
        // 不处理 2/1 的话 /bin/bash 根本不存在，proot 起不来。
        if (type == 50) {           // 2: 符号链接
            String link = str(header, 157, 100);
            File parent = target.getParentFile();
            if (parent != null) parent.mkdirs();
            // 目标可能已存在（重复解包），先删
            if (target.exists() || isSymlink(target)) {
                target.delete();
            }
            try {
                java.nio.file.Files.createSymbolicLink(
                        target.toPath(), java.nio.file.Paths.get(link));
            } catch (Exception e) {
                // 不支持软链的文件系统（极少）：退化成空文件先保底
                new FileOutputStream(target).close();
            }
            beginSkip(0);
            return;
        }
        if (type == 49) {           // 1: 硬链接
            String link = str(header, 157, 100);
            File src = safeResolve(link);
            File parent = target.getParentFile();
            if (parent != null) parent.mkdirs();
            if (target.exists() || isSymlink(target)) {
                target.delete();
            }
            try {
                java.nio.file.Files.createLink(target.toPath(), src.toPath());
            } catch (Exception e) {
                // 跨文件系统硬链不行就复制
                try {
                    java.nio.file.Files.copy(src.toPath(), target.toPath());
                } catch (Exception ignored) {
                }
            }
            beginSkip(0);
            return;
        }
        if (type == 48 || type == 55) {  // 0/7: 普通文件
            File parent = target.getParentFile();
            if (parent != null) parent.mkdirs();
            cur = new FileOutputStream(target);
            curFile = target;
            // 至少留 owner rw：解包过程中还要靠它清理/覆盖
            curMode |= 0600;
            remain = size;
            curSize = size;
            state = (size == 0) ? S_PAD : S_DATA;
            if (size == 0) {
                padSkip = 0;
                try { cur.close(); } catch (IOException ignored) {}
                cur = null;
                chmod(curFile, curMode);
                curFile = null;
            }
            return;
        }
        beginSkip(size);
    }


    /** android.system.Os.chmod 的反射句柄（保持本类零依赖，方便在桌面 JVM 上单测）。 */
    private static java.lang.reflect.Method osChmod;

    static {
        try {
            Class<?> os = Class.forName("android.system.Os");
            osChmod = os.getMethod("chmod", String.class, int.class);
        } catch (Throwable ignored) {
            osChmod = null;
        }
    }

    /** 按 tar 里的 mode 落权限。 */
    private static void chmod(File f, int mode) {
        if (f == null) return;
        if (osChmod != null) {
            try {
                osChmod.invoke(null, f.getAbsolutePath(), Integer.valueOf(mode));
                return;
            } catch (Throwable ignored) {
            }
        }
        // 桌面 JVM / 反射失败：用 File API 尽量对齐
        boolean r = (mode & 0400) != 0, w = (mode & 0200) != 0, x = (mode & 0111) != 0;
        //noinspection ResultOfMethodCallIgnored
        f.setReadable(r, false);
        //noinspection ResultOfMethodCallIgnored
        f.setWritable(w, false);
        //noinspection ResultOfMethodCallIgnored
        f.setExecutable(x, false);
    }

    /** 不走链接判断的存在检查（exists() 会因为断链返回 false）。 */
    private static boolean isSymlink(File f) {
        try {
            return java.nio.file.Files.isSymbolicLink(f.toPath());
        } catch (Exception e) {
            return false;
        }
    }

    private void beginSkip(long size) {
        cur = null;
        remain = 0;
        curSize = size;
        long r = size % BLOCK;
        padSkip = (r == 0) ? 0 : (BLOCK - r);
        state = (padSkip == 0) ? S_HEADER : S_PAD;
    }

    /**
     * 把 tar 里的相对路径解成目标文件，并拒掉越界。
     *
     * 不能用 getCanonicalFile()：
     *   Debian bookworm 是 usrmerge，/bin -> usr/bin、/lib -> usr/lib 全是软链接。
     *   tar 解包到一半时，这些链接或尚未建立、或指向尚不存在的目标，
     *   canonicalize 会报 "File name too long"（Android 对链接循环的应对）或直接失败。
     *
     * 这里只做字符串层的 . 与 .. 归一化，不碰文件系统。
     */
    private File safeResolve(String name) throws IOException {
        // tar 里的路径可能带 "./" 前缀
        String n = name;
        while (n.startsWith("./")) n = n.substring(2);
        if (n.startsWith("/")) n = n.substring(1);

        // 逐段归一化：丢空段与 "."，".." 弹栈
        java.util.ArrayDeque<String> parts = new java.util.ArrayDeque<>();
        for (String seg : n.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) {
                if (parts.isEmpty()) {
                    throw new IOException("tar 里有越界路径: " + name);
                }
                parts.removeLast();
            } else {
                parts.addLast(seg);
            }
        }
        if (parts.isEmpty()) {
            return dest;
        }

        File f = dest;
        for (String seg : parts) {
            f = new File(f, seg);
        }
        return f;
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static long oct(byte[] b, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            int c = b[i] & 0xff;
            if (c == 0 || c == 32) continue;
            if (c < 48 || c > 55) break;
            v = v * 8 + (c - 48);
        }
        return v;
    }

    public void finish() throws IOException {
        if (cur != null) {
            cur.close();
            cur = null;
        }
        // 倒序应用目录权限：先深的后浅的，避免父目录先变只读。
        for (int i = dirModes.size() - 1; i >= 0; i--) {
            Object[] e = dirModes.get(i);
            chmod((File) e[0], ((Integer) e[1]).intValue());
        }
        dirModes.clear();
    }
}
