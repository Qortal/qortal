package org.qortal.test.arbitrary;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFileChunk;
import org.qortal.arbitrary.ArbitraryDataWriter;
import org.qortal.arbitrary.misc.Service;
import org.qortal.arbitrary.stream.ChunkFiles;
import org.qortal.arbitrary.stream.NotStreamableException;
import org.qortal.arbitrary.stream.ZipDirectory;
import org.qortal.arbitrary.stream.ZipMediaDecoder;
import org.qortal.crypto.AES;
import org.qortal.crypto.Crypto;
import org.qortal.data.transaction.ArbitraryTransactionData.Compression;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.repository.DataException;
import org.qortal.settings.Settings;
import org.qortal.test.common.Common;
import org.qortal.utils.ZipUtils;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/** Reading the chunk files of a transaction, and the video in them. */
public class ChunkFilesTests extends Common {

    private static final int CHUNK_SIZE = ArbitraryDataFile.CHUNK_SIZE;
    private static final String ALGORITHM = "AES/CBC/PKCS5Padding";
    private static final long NOW = 1_700_000_000_000L;
    private static final long DAY = 24 * 60 * 60 * 1000L;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final Random random = new Random(1);
    private final byte[] signature = new byte[64];
    private String oldDataPath;
    private String oldTempDataPath;

    @Before
    public void beforeTest() throws Exception {
        random.nextBytes(signature);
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
    public void testPublishedVideo() throws Exception {
        byte[] video = randomBytes(1_300_000);
        Path source = folder.newFolder("source").toPath().resolve("My video.mp4");
        Files.write(source, video);
        ArbitraryDataWriter writer = new ArbitraryDataWriter(source, "alice", Service.VIDEO, "clip", Method.PUT, Compression.ZIP,
                null, null, null, null);
        writer.save();
        ArbitraryDataFile published = writer.getArbitraryDataFile();
        SecretKey key = new SecretKeySpec(published.getSecret(), "AES");
        // Without a transaction there is no signature yet
        ChunkFiles chunks = new ChunkFiles(null, published.getChunkHashes(), published.size());
        assertEquals(3, chunks.getCount());

        File built = folder.newFolder("built");
        ZipUtils.decryptAndUnzip(ALGORITHM, key, published.getFilePath().toString(), built.getPath());

        ZipDirectory directory = ZipDirectory.read(chunks, key, NOW);
        assertEquals(video.length, directory.getSize());
        File file = directory.getFile(built);
        assertArrayEquals(video, Files.readAllBytes(file.toPath()));
        assertEquals("My video.mp4", file.getName());

        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        try (ZipMediaDecoder decoder = new ZipMediaDecoder(directory, key)) {
            for (int i = 0; i < 3; i++) {
                decoder.decode(chunks.read(i, NOW), decoded);
                assertEquals(decoded.size(), decoder.getWritten());
                // Nearly all that has arrived can be played
                assertTrue(decoded.size() > Math.min((i + 1) * CHUNK_SIZE, video.length) - 5000);
                assertArrayEquals(Arrays.copyOf(video, decoded.size()), decoded.toByteArray());
            }
            decoder.finish();
        }
        assertEquals(video.length, decoded.size());
    }

    @Test
    public void testLastChunkOfAnyLength() throws Exception {
        SecretKey key = AES.generateKey(256);
        byte[] bytes = randomBytes(CHUNK_SIZE);
        int overhead = publish(Arrays.copyOf(bytes, CHUNK_SIZE - 1000), key).length - (CHUNK_SIZE - 1000);
        for (int length = 16; length <= 256; length += 16) {
            byte[] video = Arrays.copyOf(bytes, CHUNK_SIZE + length - overhead);
            byte[] encrypted = publish(video, key);
            byte[] first = Arrays.copyOf(encrypted, CHUNK_SIZE);
            byte[] last = Arrays.copyOfRange(encrypted, CHUNK_SIZE, encrypted.length);
            assertEquals(length, last.length);
            ChunkFiles chunks = new ChunkFiles(signature, hashes(first, last), encrypted.length);
            assertNull(ZipDirectory.read(chunks, key, NOW));

            save(last);
            ZipDirectory directory = ZipDirectory.read(chunks, key, NOW);
            // 157 bytes are needed, besides the first block and 1 to 16 bytes of padding
            if (length < 157 + 16 + 1) {
                assertNull("Last chunk of " + length + " bytes", directory);
            } else if (length >= 157 + 16 + 16) {
                assertNotNull("Last chunk of " + length + " bytes", directory);
            }

            save(first);
            directory = ZipDirectory.read(chunks, key, NOW);
            assertEquals(video.length, directory.getSize());
            ByteArrayOutputStream decoded = new ByteArrayOutputStream();
            try (ZipMediaDecoder decoder = new ZipMediaDecoder(directory, key)) {
                decoder.decode(chunks.read(0, NOW), decoded);
                decoder.decode(chunks.read(1, NOW), decoded);
                decoder.finish();
            }
            assertArrayEquals(video, decoded.toByteArray());
        }
    }

    @Test
    public void testDirectoryNotFound() throws Exception {
        SecretKey key = AES.generateKey(256);
        // The end record says that the directory is at the start of the zip
        byte[] zip = new byte[CHUNK_SIZE + 1000];
        System.arraycopy(new byte[] {'P', 'K', 5, 6}, 0, zip, zip.length - 22, 4);
        byte[] encrypted = encrypt(zip, key);
        byte[] first = Arrays.copyOf(encrypted, CHUNK_SIZE);
        byte[] last = Arrays.copyOfRange(encrypted, CHUNK_SIZE, encrypted.length);
        save(first);
        save(last);
        try {
            ZipDirectory.read(new ChunkFiles(signature, hashes(first, last), encrypted.length), key, NOW);
            fail();
        } catch (NotStreamableException e) {
            // Expected
        }
    }

    @Test
    public void testDamagedChunkIsDeletedAlone() throws Exception {
        byte[][] parts = {randomBytes(CHUNK_SIZE), randomBytes(CHUNK_SIZE), randomBytes(CHUNK_SIZE), randomBytes(160)};
        ChunkFiles chunks = new ChunkFiles(signature, hashes(parts), 3 * CHUNK_SIZE + 160);
        assertNull(chunks.read(1, NOW));
        assertFalse(chunks.areThereFrom(3));
        for (byte[] part : parts) {
            save(part);
        }
        assertTrue(chunks.areThereFrom(0));

        // Half written
        Path path = getPath(parts[1]);
        Files.write(path, Arrays.copyOf(parts[1], 1000));
        Files.setLastModifiedTime(path, FileTime.fromMillis(NOW));
        assertNull(chunks.read(1, NOW));
        assertNull(chunks.read(1, NOW + 5_000));
        assertTrue(chunks.areThereFrom(0));
        assertNull(chunks.read(1, NOW + 5_001));
        assertFalse(Files.exists(path));
        assertFalse(chunks.areThereFrom(0));
        assertFalse(chunks.areThereFrom(1));
        assertTrue(chunks.areThereFrom(2));

        save(parts[1]);
        for (int i = 0; i < parts.length; i++) {
            Files.setLastModifiedTime(getPath(parts[i]), FileTime.fromMillis(NOW));
            assertArrayEquals(parts[i], chunks.read(i, NOW + DAY));
        }
        assertTrue(chunks.areThereFrom(0));
    }

    @Test
    public void testOtherChunkSizeIsRefusedAndKept() throws Exception {
        // As many chunks as with our size, some of them shorter and some longer
        for (int[] lengths : new int[][] {{500_000, 500_000, 450_000}, {600_000, 600_000, 250_000}}) {
            byte[][] parts = Arrays.stream(lengths).mapToObj(this::randomBytes).toArray(byte[][]::new);
            ChunkFiles chunks = new ChunkFiles(signature, hashes(parts), 1_450_000);
            for (int i = 0; i < parts.length; i++) {
                save(parts[i]);
                Files.setLastModifiedTime(getPath(parts[i]), FileTime.fromMillis(NOW));
                try {
                    chunks.read(i, NOW + DAY);
                    fail();
                } catch (NotStreamableException e) {
                    // Expected
                }
            }
            assertTrue(chunks.areThereFrom(0));
        }
    }

    @Test
    public void testUnusableChunkLists() throws Exception {
        byte[] hash = randomBytes(32);
        new ChunkFiles(signature, List.of(hash, hash), 2 * CHUNK_SIZE);
        new ChunkFiles(signature, List.of(hash, hash), CHUNK_SIZE + 16);

        assertUnusable(null, 2 * CHUNK_SIZE);
        assertUnusable(List.of(), 0);
        assertUnusable(List.of(hash), CHUNK_SIZE);
        assertUnusable(List.of(hash, hash), CHUNK_SIZE);
        assertUnusable(List.of(hash, hash), 2 * CHUNK_SIZE + 16);
        assertUnusable(List.of(hash, hash), CHUNK_SIZE + 24);
        assertUnusable(List.of(hash, randomBytes(31)), 2 * CHUNK_SIZE);
        assertUnusable(Arrays.asList(null, hash), 2 * CHUNK_SIZE);
    }

    private void assertUnusable(List<byte[]> hashes, long size) throws DataException {
        try {
            new ChunkFiles(signature, hashes, size);
            fail();
        } catch (NotStreamableException e) {
            // Expected
        }
    }

    /** Zips and encrypts like ArbitraryDataWriter. */
    private byte[] publish(byte[] video, SecretKey key) throws Exception {
        File source = new File(folder.getRoot(), "video.mp4");
        File zipped = new File(folder.getRoot(), "data.zip");
        FileUtils.writeByteArrayToFile(source, video);
        ZipUtils.zip(source.getPath(), zipped.getPath(), "data");
        return encrypt(FileUtils.readFileToByteArray(zipped), key);
    }

    private byte[] encrypt(byte[] zip, SecretKey key) throws Exception {
        File zipped = new File(folder.getRoot(), "data.zip");
        File encrypted = new File(folder.getRoot(), "data.zip.encrypted");
        FileUtils.writeByteArrayToFile(zipped, zip);
        AES.encryptFile(ALGORITHM, key, zipped.getPath(), encrypted.getPath());
        return FileUtils.readFileToByteArray(encrypted);
    }

    private void save(byte[] chunk) throws DataException {
        new ArbitraryDataFileChunk(chunk, signature).save();
    }

    private Path getPath(byte[] chunk) throws DataException {
        return ArbitraryDataFileChunk.fromHash(Crypto.digest(chunk), signature).getFilePath();
    }

    private static List<byte[]> hashes(byte[]... chunks) {
        return Arrays.stream(chunks).map(Crypto::digest).collect(Collectors.toList());
    }

    private byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }

}
