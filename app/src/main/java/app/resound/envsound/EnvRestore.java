package app.resound.envsound;

import java.io.*;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** Android 还原器。输入摘要来自受信任的清单，0 指麒麟 NNAPI 候选图。 */
public final class EnvRestore {
    private static final int BLOCK = 256;
    private static final int LIMIT = 80 * 1024 * 1024;

    private static void check(boolean value) throws IOException {
        if (!value) throw new IOException("环境音资源未通过校验");
    }

    private static byte[] sha(InputStream in) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) >= 0;) md.update(buf, 0, n);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static byte[] hash(String s) throws IOException {
        check(s.matches("[a-f0-9]{64}"));
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++)
            bytes[i] = (byte) Integer.parseInt(s.substring(2*i, 2*i+2), 16);
        return bytes;
    }

    private static DataInputStream checked(FileInputStream f, byte[] expected) throws IOException {
        check(f.getChannel().size() <= LIMIT + 4 * 1024 * 1024);
        check(MessageDigest.isEqual(sha(f), expected));
        f.getChannel().position(0);
        return new DataInputStream(f);
    }

    private static void copy(DataInputStream stream, MappedByteBuffer target,
                             byte[] buf, int count) throws IOException {
        while (count > 0) {
            int n = Math.min(count, buf.length);
            stream.readFully(buf, 0, n);
            target.put(buf, 0, n);
            count -= n;
        }
    }

    // 仅把索引放入堆中。按序读一次公共池，将共享块写到输出文件对应位置。
    private static void scatter(DataInputStream base, DataInputStream part, int blocks,
                                int count, MappedByteBuffer target) throws IOException {
        int[] first = new int[blocks + 1];
        int[] next = new int[count + 1];
        int[] offsets = new int[count + 1];
        long end = 0;
        for (int i = 1; i <= count; i++) {
            int gap = part.readInt();
            check(gap >= 0 && end + gap + BLOCK <= target.capacity());
            offsets[i] = (int) end + gap;
            end += gap + BLOCK;
        }
        long key = 0;
        for (int i = 1; i <= count; i++) {
            key += part.readInt();
            check(key > 0 && key <= blocks);
            next[i] = first[(int) key];
            first[(int) key] = i;
        }
        byte[] buf = new byte[65536];
        for (int i = 1; i <= count; i++) {
            copy(part, target, buf, offsets[i] - target.position());
            target.position(offsets[i] + BLOCK);
        }
        copy(part, target, buf, target.remaining());
        for (int k = 1; k <= blocks; k++) {
            base.readFully(buf, 0, BLOCK);
            for (int i = first[k]; i != 0; i = next[i]) {
                target.position(offsets[i]);
                target.put(buf, 0, BLOCK);
            }
        }
        check(part.read() == -1 && base.read() == -1);
    }

    private static DataInputStream inflate(InputStream src, Inflater z) {
        return new DataInputStream(new BufferedInputStream(new InflaterInputStream(src, z, 32768), 65536));
    }

    private static void complete(Inflater z, InputStream raw) throws IOException {
        check(z.finished() && z.getRemaining() == 0 && raw.read() == -1);
    }

    static void restore(int chip, File pool, File diff, byte[] poolHash, byte[] diffHash,
                        File output) throws IOException {
        check(chip == 0 || chip == 8450 || chip == 8475 || chip == 8550 ||
              chip == 8650 || chip == 8750 || chip == 8850);
        check(!output.getCanonicalFile().equals(pool.getCanonicalFile()) &&
              !output.getCanonicalFile().equals(diff.getCanonicalFile()));
        try (FileInputStream a = new FileInputStream(pool); FileInputStream b = new FileInputStream(diff)) {
            DataInputStream p = checked(a, poolHash);
            DataInputStream d = checked(b, diffHash);
            check(p.readLong() == 0x454e56504f4f4c31L && d.readLong() == 0x454e564449464632L);
            int blocks = p.readInt();
            check(blocks > 0 && blocks <= LIMIT / BLOCK && d.readInt() == chip);
            int size = d.readInt();
            check(size > 0 && size <= LIMIT && d.readInt() == blocks);
            int count = d.readInt();
            check(count > 0 && count <= size / BLOCK);
            byte[] pinned = new byte[32], model = new byte[32];
            d.readFully(pinned);
            d.readFully(model);
            check(Arrays.equals(pinned, poolHash));
            File tmp = File.createTempFile("env-", ".tmp", output.getAbsoluteFile().getParentFile());
            try {
                try (RandomAccessFile f = new RandomAccessFile(tmp, "rw")) {
                    // 先实际写入，空间不足时提前终止，避免映射稀疏文件后写入失败。
                    byte[] zeros = new byte[65536];
                    for (int n = size; n > 0; n -= zeros.length) f.write(zeros, 0, Math.min(n, zeros.length));
                    MappedByteBuffer dst = f.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, size);
                    Inflater x = new Inflater(), y = new Inflater();
                    try {
                        scatter(inflate(p, x), inflate(d, y), blocks, count, dst);
                        complete(x, p);
                        complete(y, d);
                        dst.force();
                    } finally {
                        x.end();
                        y.end();
                    }
                }
                try (FileInputStream restored = new FileInputStream(tmp)) {
                    check(tmp.length() == size && MessageDigest.isEqual(sha(restored), model));
                }
                Files.move(tmp.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE,
                           StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp.toPath());
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 6) throw new IllegalArgumentException("芯片编号 共享文件 差量文件 共享摘要 差量摘要 输出文件");
        long start = System.nanoTime();
        restore(Integer.parseInt(args[0]), new File(args[1]), new File(args[2]), hash(args[3]),
                hash(args[4]), new File(args[5]));
        System.out.println(args[0] + " OK " + (System.nanoTime() - start) / 1000000 + " ms");
    }
}
