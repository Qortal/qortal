package org.qortal.test.arbitrary;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.commons.lang3.reflect.MethodUtils;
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
import org.qortal.arbitrary.stream.ZipDirectory;
import org.qortal.arbitrary.stream.ZipEndDecoder;
import org.qortal.data.transaction.ArbitraryTransactionData.Compression;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.settings.Settings;
import org.qortal.test.common.Common;
import org.qortal.test.common.PublishedVideo;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The end of really published files, without the chunks before it. */
public class ZipEndDecoderTests extends Common {

    private static final int CHUNK_SIZE = ArbitraryDataFile.CHUNK_SIZE;
    private static final long NOW = 1_700_000_000_000L;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final Random random = new Random(1);
    private String oldDataPath;
    private String oldTempDataPath;

    private byte[] video;
    private SecretKey key;
    private ChunkFiles chunks;
    private ZipDirectory directory;
    private final List<Path> chunkPaths = new ArrayList<>();
    private final List<byte[]> chunkBytes = new ArrayList<>();
    private Path file;

    @Before
    public void beforeTest() throws Exception {
        oldDataPath = (String) FieldUtils.readField(Settings.getInstance(), "dataPath", true);
        oldTempDataPath = (String) FieldUtils.readField(Settings.getInstance(), "tempDataPath", true);
        setPaths(folder.newFolder("data").getPath(), folder.newFolder("temp").getPath());
        file = folder.newFile("decoded").toPath();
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
    public void testIndexAtTheEnd() throws Exception {
        for (int indexLength : new int[] {1000, 300_000, 1_500_000}) {
            publish(PublishedVideo.createMp4WithIndexAtEnd(4_000_000, indexLength));
            int start = video.length - indexLength;
            ZipEndDecoder decoder = new ZipEndDecoder(directory, key, start);
            removeChunks();
            int count = 0;
            int needed = 0;
            while (needed == 0 && ++count < chunks.getCount()) {
                assertEquals(0, decoder.decode(chunks, file, NOW));
                putBack(chunks.getCount() - count);
                needed = decoder.decode(chunks, file, NOW);
            }
            assertEquals(count, needed);
            assertTrue(count <= ZipEndDecoder.getUsualChunkCount(indexLength));
            assertEnd(start);
        }
    }

    @Test
    public void testIndexThatDoesNotGetSmaller() throws Exception {
        publish(PublishedVideo.createMp4(4_000_000, 1_500_000, false));
        int start = video.length - 1_500_000;
        ZipEndDecoder decoder = new ZipEndDecoder(directory, key, start);
        assertEquals(3, decoder.getWantedChunkCount());
        keepLast(3);
        assertEquals(0, decoder.decode(chunks, file, NOW));
        assertEquals("More than usual", 5, decoder.getWantedChunkCount());
        keepLast(5);
        assertTrue(decoder.decode(chunks, file, NOW) > 0);
        assertEnd(start);
    }

    @Test
    public void testChunksThatAreNotCompleteYet() throws Exception {
        publish(PublishedVideo.createMp4WithIndexAtEnd(4_000_000, 1_000_000));
        int start = video.length - 1_000_000;
        ZipEndDecoder decoder = new ZipEndDecoder(directory, key, start);
        int last = chunks.getCount() - 1;
        Files.write(chunkPaths.get(last - 1), Arrays.copyOf(chunkBytes.get(last - 1), 1000));
        long now = System.currentTimeMillis();
        assertEquals(0, decoder.decode(chunks, file, now));
        putBack(last - 1);
        assertTrue(decoder.decode(chunks, file, now) > 0);
        assertEnd(start);
    }

    @Test
    public void testWithoutStoredBlocks() throws Exception {
        byte[] content = new byte[3_000_000];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (random.nextInt(16) + 'a');
        }
        publish(content);
        ZipEndDecoder decoder = new ZipEndDecoder(directory, key, content.length - 1000);
        keepLast(2);
        assertEquals(0, decoder.decode(chunks, file, NOW));
        assertEquals("One more could have the block that is missing", 3, decoder.getWantedChunkCount());
        keepLast(3);
        assertEquals(0, decoder.decode(chunks, file, NOW));
        assertEquals("No others help", 0, decoder.getWantedChunkCount());
    }

    @Test
    public void testZipThatIsShorterThanUsual() throws Exception {
        // Its index alone would usually have more chunks than there are
        byte[] content = Arrays.copyOf(PublishedVideo.createMp4(1_700_000, 1000, true), 7_000_000);
        for (int i = 0; i < 1_700_000; i++) {
            content[i] = (byte) ('a' + (content[i] & 15));
        }
        publish(content);
        assertEquals(2, chunks.getCount());
        ZipEndDecoder decoder = new ZipEndDecoder(directory, key, 1_700_000);
        assertEquals(0, decoder.decode(chunks, file, NOW));
        assertEquals("Tried with all there are", 0, decoder.getWantedChunkCount());
    }

    @Test
    public void testOnlyRightBytesAreWritten() throws Exception {
        int found = 0;
        int refused = 0;
        for (int i = 0; i < 40; i++) {
            // Parts that come twice: blocks refer to what is up to 32 KiB before them
            byte[] content = new byte[1_700_000];
            random.nextBytes(content);
            for (int j = 0; j < 400; j++) {
                int length = 10 + random.nextInt(i % 2 == 0 ? 300 : 9000);
                int from = random.nextInt(content.length - length - 33_000);
                System.arraycopy(content, from, content, from + 1 + random.nextInt(32_768), length);
            }
            publish(content);
            keepLast(2);
            // Around the first block that can be read, with what refers to the bytes before it
            int start = content.length - content.length % CHUNK_SIZE - CHUNK_SIZE + random.nextInt(60_000);
            Files.write(file, new byte[0]);
            if (new ZipEndDecoder(directory, key, start).decode(chunks, file, NOW) > 0) {
                assertEnd(start);
                found++;
            } else {
                refused++;
            }
        }
        // Otherwise this test shows little
        assertTrue(found + " found, " + refused + " refused", found >= 5 && refused >= 5);
    }

    @Test(timeout = 30_000)
    public void testZipWithManyPossibleStarts() throws Exception {
        // Every eighth byte looks like the start of a block, and all these blocks are followed by others for long
        byte[] content = new byte[6_000_000];
        random.nextBytes(content);
        for (int i = 0; i + 8 <= content.length; i += 8) {
            content[i] = 0;
            content[i + 1] = 1;
            content[i + 2] = (byte) 0xFF;
            content[i + 3] = (byte) 0xFE;
        }
        publish(content);
        ZipEndDecoder decoder = new ZipEndDecoder(directory, key, content.length - 4_000_000);
        if (decoder.decode(chunks, file, NOW) > 0) {
            assertEnd(content.length - 4_000_000);
        }
    }

    @Test(timeout = 30_000)
    public void testBlocksWithoutContent() throws Exception {
        publish(PublishedVideo.createMp4WithIndexAtEnd(4_000_000, 1_000_000));
        // Every fourth byte at the start looks like the start of a block, and behind all these are only empty ones, up to a wrong one
        byte[] zip = new byte[4 * CHUNK_SIZE];
        int emptyBlocks = 60_004;
        for (int i = emptyBlocks; i + 5 < zip.length; i += 5) {
            zip[i + 3] = (byte) 0xFF;
            zip[i + 4] = (byte) 0xFF;
        }
        Arrays.fill(zip, zip.length - 10, zip.length, (byte) 7);
        ByteBuffer blocks = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 4; i < emptyBlocks - 300; i += 4) {
            int length = emptyBlocks - i - 4;
            blocks.putShort(i, (short) length).putShort(i + 2, (short) ~length);
        }
        ZipEndDecoder decoder = new ZipEndDecoder(directory, key, video.length - 1_000_000);
        try (SeekableByteChannel out = Files.newByteChannel(file, StandardOpenOption.WRITE)) {
            long started = System.nanoTime();
            assertEquals(false, MethodUtils.invokeMethod(decoder, true, "unpack", zip, zip.length, out));
            long seconds = (System.nanoTime() - started) / 1_000_000_000;
            assertTrue(seconds + " s", seconds < 6);
        }
        assertEquals("Given up", 0, decoder.getWantedChunkCount());
        assertEquals(0, decoder.decode(chunks, file, NOW));
        assertEquals(0, Files.size(file));
    }

    /** Deflated, as all videos were before Core stored them in the zip as they are. */
    private void publish(byte[] content) throws Exception {
        video = content;
        Path source = Files.createTempDirectory(folder.getRoot().toPath(), "source").resolve("My video.mp4");
        Files.write(source, video);
        ArbitraryDataWriter writer = new ArbitraryDataWriter(source, "alice", Service.DOCUMENT, "clip", Method.PUT, Compression.ZIP,
                null, null, null, null);
        writer.save();
        ArbitraryDataFile published = writer.getArbitraryDataFile();
        key = new SecretKeySpec(published.getSecret(), "AES");
        chunks = new ChunkFiles(null, published.getChunkHashes(), published.size());
        directory = ZipDirectory.read(chunks, key, NOW);
        chunkPaths.clear();
        chunkBytes.clear();
        for (byte[] hash : published.getChunkHashes()) {
            Path path = ArbitraryDataFileChunk.fromHash(hash, null).getFilePath();
            chunkPaths.add(path);
            chunkBytes.add(Files.readAllBytes(path));
        }
    }

    private void removeChunks() throws Exception {
        for (Path path : chunkPaths) {
            Files.deleteIfExists(path);
        }
    }

    private void putBack(int index) throws Exception {
        Files.write(chunkPaths.get(index), chunkBytes.get(index));
    }

    private void keepLast(int count) throws Exception {
        removeChunks();
        for (int i = Math.max(0, chunks.getCount() - count); i < chunks.getCount(); i++) {
            putBack(i);
        }
    }

    private void assertEnd(int start) throws Exception {
        assertEquals(video.length, Files.size(file));
        byte[] end = new byte[video.length - start];
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            in.seek(start);
            in.readFully(end);
        }
        assertArrayEquals(Arrays.copyOfRange(video, start, video.length), end);
    }

}
