package org.qortal.test.arbitrary;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.commons.lang3.reflect.MethodUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataWriter;
import org.qortal.arbitrary.misc.Service;
import org.qortal.crypto.AES;
import org.qortal.data.transaction.ArbitraryTransactionData.Compression;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.settings.Settings;
import org.qortal.test.common.Common;
import org.qortal.utils.ZipUtils;

import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

/** What is in the zips that we publish: video and audio as it is, everything else deflated. */
public class ArbitraryDataWriterZipTests extends Common {

    private static final byte[] MP4 = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 2, 0};
    private static final byte[] WEBM = {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 1, 0, 0, 0, 0, 0, 0, 0x1F, 0x42, (byte) 0x86, (byte) 0x81, 1};
    private static final byte[] MP3 = {(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0x64, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    private static final byte[] WAV = "RIFF....WAVEfmt ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TEXT = "WEBVTT\n\n00:01.00".getBytes(StandardCharsets.US_ASCII);

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private String oldDataPath;
    private String oldTempDataPath;

    @Before
    public void beforeTest() throws Exception {
        oldDataPath = (String) FieldUtils.readField(Settings.getInstance(), "dataPath", true);
        oldTempDataPath = (String) FieldUtils.readField(Settings.getInstance(), "tempDataPath", true);
        setPaths(folder.newFolder("data").getPath(), folder.newFolder("temp").getPath());
    }

    @After
    public void afterTest() throws Exception {
        setPaths(oldDataPath, oldTempDataPath);
    }

    private static void setPaths(String dataPath, String tempDataPath) throws IllegalAccessException {
        FieldUtils.writeField(Settings.getInstance(), "dataPath", dataPath, true);
        FieldUtils.writeField(Settings.getInstance(), "tempDataPath", tempDataPath, true);
    }

    @Test
    public void testVideoAndAudioAreStored() throws Exception {
        assertStored(Service.VIDEO, "My video.mp4", MP4);
        assertStored(Service.VIDEO, "a & b (1).webm", WEBM);
        assertStored(Service.AUDIO, "song.mp3", MP3);
        assertStored(Service.AUDIO, "song.m4a", MP4);
        assertStored(Service.FILE, "song.mp3", MP3);
        // The first bytes count, not the name
        assertStored(Service.VIDEO, "video", MP4);
    }

    @Test
    public void testOtherFileNames() throws Exception {
        assumeTrue("UTF-8".equals(System.getProperty("sun.jnu.encoding")));
        assertStored(Service.VIDEO, "caf\u00e9 \u65e5\u672c \ud83d\ude00.mp4", MP4);
    }

    private void assertStored(Service service, String filename, byte[] firstBytes) throws Exception {
        for (int length : new int[] {16, 100_000, 1_300_000}) {
            byte[] content = createContent(firstBytes, length);
            Path file = createFile(filename, content);
            byte[] zip = publish(service, file);
            assertEquals(ZipEntry.STORED, readMethod(zip, "data/" + filename));
            assertUnzips(zip, filename, content);
            assertArrayEquals("The source must stay as it is", content, Files.readAllBytes(file));
            // Alone in a folder it is the same resource
            assertEquals(ZipEntry.STORED, readMethod(publish(service, file.getParent()), "data/" + filename));
        }
    }

    @Test
    public void testOthersAreDeflated() throws Exception {
        assertDeflated(Service.AUDIO, "sound.wav", WAV);
        assertDeflated(Service.VIDEO, "video.avi", "RIFF....AVI LIST".getBytes(StandardCharsets.US_ASCII));
        assertDeflated(Service.VIDEO, "video.mp4", TEXT);
        assertDeflated(Service.AUDIO, "song.mp3", "<!DOCTYPE html> ".getBytes(StandardCharsets.US_ASCII));
        assertDeflated(Service.VIDEO, "subtitles.txt", "\ufeffWEBVTT..".getBytes(StandardCharsets.UTF_16LE));

        // Media of other services
        assertDeflated(Service.DOCUMENT, "video.mp4", MP4);
        assertDeflated(Service.FILE, "text.mp3", TEXT);
    }

    private void assertDeflated(Service service, String filename, byte[] firstBytes) throws Exception {
        byte[] content = createContent(firstBytes, 100_000);
        Path file = createFile(filename, content);
        byte[] zip = publish(service, file);
        assertEquals(ZipEntry.DEFLATED, readMethod(zip, "data/" + filename));
        assertUnzips(zip, filename, content);
        assertSameZip(zipAsBefore(file), zip);
    }

    @Test
    public void testSeveralFilesAreDeflated() throws Exception {
        Path directory = Files.createTempDirectory(folder.getRoot().toPath(), "source");
        for (String filename : List.of("a.mp4", "b.mp4")) {
            Files.write(directory.resolve(filename), createContent(MP4, 100_000));
        }
        byte[] zip = publish(Service.DOCUMENT, directory);
        assertEquals(ZipEntry.DEFLATED, readMethod(zip, "data/a.mp4"));
        assertEquals(ZipEntry.DEFLATED, readMethod(zip, "data/b.mp4"));
        assertSameZip(zipAsBefore(directory), zip);

        // As a video they are refused before that
        assertEquals(false, MethodUtils.invokeMethod(createWriter(Service.VIDEO, directory), true, "isCompressedMedia"));
    }

    @Test
    public void testFileThatMayBeTooLargeIsDeflated() throws Exception {
        Path file = createFile("video.mp4", MP4);
        for (long difference : new long[] {-1, 0, 1}) {
            long size = ArbitraryDataFile.MAX_FILE_SIZE - 10 * 1024 + difference;
            try (RandomAccessFile out = new RandomAccessFile(file.toFile(), "rw")) {
                out.setLength(size); // Sparse
            }
            ArbitraryDataWriter writer = createWriter(Service.VIDEO, file);
            assertEquals(size + " bytes", difference <= 0, MethodUtils.invokeMethod(writer, true, "isCompressedMedia"));
        }
    }

    @Test
    public void testFileThatChangesIsRefused() throws Exception {
        // Has another content each time it is read
        String changing = "/proc/sys/kernel/random/uuid";
        assumeTrue(Files.exists(Paths.get(changing)));
        File zip = folder.newFile("changed.zip");
        try {
            ZipUtils.zipStored(changing, zip.getPath(), "data");
            fail("Nobody could unpack it");
        } catch (IOException e) {
            assertEquals("The file was changed while it was zipped", e.getMessage());
        }
    }

    private static byte[] createContent(byte[] firstBytes, int length) {
        byte[] content = new byte[length];
        new Random(length).nextBytes(content);
        System.arraycopy(firstBytes, 0, content, 0, 16);
        return content;
    }

    private Path createFile(String filename, byte[] content) throws IOException {
        Path file = Files.createTempDirectory(folder.getRoot().toPath(), "source").resolve(filename);
        Files.write(file, content);
        return file;
    }

    private static ArbitraryDataWriter createWriter(Service service, Path path) {
        return new ArbitraryDataWriter(path, "alice", service, "clip", Method.PUT, Compression.ZIP, null, null, null, null);
    }

    /** @return the zip that others download, after decrypting it */
    private byte[] publish(Service service, Path path) throws Exception {
        ArbitraryDataWriter writer = createWriter(service, path);
        writer.save();
        ArbitraryDataFile published = writer.getArbitraryDataFile();
        Path zip = folder.getRoot().toPath().resolve("decrypted.zip");
        AES.decryptFile("AES/CBC/PKCS5Padding", new SecretKeySpec(published.getSecret(), "AES"), published.getFilePath().toString(), zip.toString());
        published.deleteAll(true);
        return Files.readAllBytes(zip);
    }

    private byte[] zipAsBefore(Path path) throws Exception {
        Path zip = folder.getRoot().toPath().resolve("before.zip");
        ZipUtils.zip(path.toString(), zip.toString(), "data");
        return Files.readAllBytes(zip);
    }

    /** Except for the times in it. */
    private static void assertSameZip(byte[] expected, byte[] actual) {
        assertArrayEquals(withoutTimes(expected), withoutTimes(actual));
    }

    private static byte[] withoutTimes(byte[] zip) {
        ByteBuffer buffer = ByteBuffer.wrap(zip.clone()).order(ByteOrder.LITTLE_ENDIAN);
        int entryCount = buffer.getShort(zip.length - ZipEntry.ENDHDR + ZipEntry.ENDTOT);
        int entry = buffer.getInt(zip.length - ZipEntry.ENDHDR + ZipEntry.ENDOFF);
        for (int i = 0; i < entryCount; i++) {
            buffer.putInt(entry + ZipEntry.CENTIM, 0);
            buffer.putInt(buffer.getInt(entry + ZipEntry.CENOFF) + ZipEntry.LOCTIM, 0);
            entry += ZipEntry.CENHDR + buffer.getShort(entry + ZipEntry.CENNAM);
        }
        return buffer.array();
    }

    /** From the header before the file, which older versions of Core read. */
    private static int readMethod(byte[] zip, String name) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (entry.getName().equals(name)) {
                    return entry.getMethod();
                }
            }
        }
        throw new IOException(name + " isn't in the zip");
    }

    /** With plain Java, and with what builds a resource. */
    private void assertUnzips(byte[] zip, String filename, byte[] content) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                entries.put(entry.getName(), in.readAllBytes());
            }
        }
        assertEquals(List.of("data/", "data/" + filename), List.copyOf(entries.keySet()));
        assertArrayEquals(content, entries.get("data/" + filename));

        Path zipFile = Files.write(folder.getRoot().toPath().resolve("published.zip"), zip);
        Path target = Files.createTempDirectory(folder.getRoot().toPath(), "unzipped");
        ZipUtils.unzip(zipFile.toString(), target.toString());
        assertTrue(Files.isRegularFile(target.resolve("data").resolve(filename)));
        assertEquals(1, target.resolve("data").toFile().list().length);
        assertTrue(Arrays.equals(content, Files.readAllBytes(target.resolve("data").resolve(filename))));
        assertFalse(Files.exists(target.resolve(filename)));
    }

}
