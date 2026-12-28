package org.qortal.test.common;

import org.mockito.MockedStatic;
import org.qortal.account.PrivateKeyAccount;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.misc.Service;
import org.qortal.arbitrary.stream.MediaFormat;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.data.transaction.RegisterNameTransactionData;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.test.common.transaction.TestTransaction;
import org.qortal.transaction.RegisterNameTransaction;
import org.qortal.utils.Base58;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/** A published resource whose files were taken away, to put them back one by one as if they were downloaded. */
public class PublishedVideo {

    public static final String FILENAME = "My video.mp4";

    private static final Random RANDOM = new Random();

    public final ArbitraryTransactionData transactionData;
    public final String signature58;
    private final Path metadataPath;
    private final byte[] metadata;
    private final List<Path> chunkPaths = new ArrayList<>();
    private final List<byte[]> chunks = new ArrayList<>();

    private PublishedVideo(ArbitraryTransactionData transactionData) throws DataException, IOException {
        this.transactionData = transactionData;
        this.signature58 = Base58.encode(transactionData.getSignature());

        ArbitraryDataFile completeFile = ArbitraryDataFile.fromTransactionData(transactionData);
        this.metadataPath = completeFile.getMetadataFile().getFilePath();
        this.metadata = Files.readAllBytes(this.metadataPath);
        for (byte[] hash : completeFile.getChunkHashes()) {
            Path path = ArbitraryDataFile.fromHash(hash, transactionData.getSignature()).getFilePath();
            this.chunkPaths.add(path);
            this.chunks.add(Files.readAllBytes(path));
        }
        completeFile.deleteAll(true);
    }

    public static void registerName(String name, String account) throws DataException {
        try (final Repository repository = RepositoryManager.getRepository()) {
            PrivateKeyAccount owner = Common.getTestAccount(repository, account);
            RegisterNameTransactionData transactionData = new RegisterNameTransactionData(TestTransaction.generateBase(owner), name, "");
            transactionData.setFee(new RegisterNameTransaction(null, null).getUnitFee(transactionData.getTimestamp()));
            TransactionUtils.signAndMint(repository, transactionData, owner);
        }
    }

    public static PublishedVideo publish(String name, String account, String identifier, byte[] content) throws DataException, IOException {
        return publish(name, account, Service.VIDEO, identifier, content, ArbitraryDataFile.CHUNK_SIZE);
    }

    /** Deflated, as all videos were before Core stored them in the zip as they are. */
    public static PublishedVideo publish(String name, String account, Service service, String identifier, byte[] content,
                                         int chunkSize) throws DataException, IOException {
        try (MockedStatic<MediaFormat> mediaFormat = mockStatic(MediaFormat.class, CALLS_REAL_METHODS)) {
            mediaFormat.when(() -> MediaFormat.isCompressedMedia(any())).thenReturn(false);
            return publishNow(name, account, service, identifier, content, chunkSize);
        }
    }

    /** As Core does it now. */
    public static PublishedVideo publishStored(String name, String account, String identifier, byte[] content) throws DataException, IOException {
        return publishNow(name, account, Service.VIDEO, identifier, content, ArbitraryDataFile.CHUNK_SIZE);
    }

    private static PublishedVideo publishNow(String name, String account, Service service, String identifier, byte[] content,
                                             int chunkSize) throws DataException, IOException {
        Path folder = Files.createTempDirectory("video");
        Path file = folder.resolve(FILENAME);
        try (final Repository repository = RepositoryManager.getRepository()) {
            Files.write(file, content);
            PrivateKeyAccount owner = Common.getTestAccount(repository, account);
            ArbitraryUtils.createAndMintTxn(repository, Base58.encode(owner.getPublicKey()), file, name, identifier,
                    Method.PUT, service, owner, chunkSize);
            byte[] signature = repository.getArbitraryRepository().getLatestSignature(service, name, identifier);
            return new PublishedVideo(repository.getArbitraryRepository().getSingleTransactionBySignature(signature));
        } finally {
            Files.deleteIfExists(file);
            Files.delete(folder);
        }
    }

    /** An MP4 with an index of this length at the start or the end. The rest is random. */
    public static byte[] createMp4(int size, int indexLength, boolean isIndexInFront) {
        byte[] content = new byte[size];
        RANDOM.nextBytes(content);
        ByteBuffer buffer = ByteBuffer.wrap(content);
        int mediaLength = size - 24 - indexLength;
        putBox(buffer, 0, 24, "ftyp");
        putBox(buffer, isIndexInFront ? 24 : 24 + mediaLength, indexLength, "moov");
        putBox(buffer, isIndexInFront ? 24 + indexLength : 24, mediaLength, "mdat");
        return content;
    }

    /** The same with an index at the end that gets smaller in the zip, as a real one: numbers of 4 bytes, most of them small. */
    public static byte[] createMp4WithIndexAtEnd(int size, int indexLength) {
        byte[] content = createMp4(size, indexLength, false);
        ByteBuffer index = ByteBuffer.wrap(content);
        for (int position = size - indexLength + 8; position + 4 <= size; position += 4) {
            index.putInt(position, RANDOM.nextInt(8) == 0 ? RANDOM.nextInt(200_000) : RANDOM.nextInt(3000));
        }
        return content;
    }

    /** One that can only be played when all of it is there: its index is in fragments. */
    public static byte[] createFragmentedMp4(int size) {
        byte[] content = createMp4(size, 1000, true);
        System.arraycopy("moof".getBytes(StandardCharsets.US_ASCII), 0, content, 24 + 1000 + 4, 4);
        return content;
    }

    private static void putBox(ByteBuffer buffer, int position, int length, String type) {
        buffer.position(position);
        buffer.putInt(length).put(type.getBytes(StandardCharsets.US_ASCII));
    }

    public int getChunkCount() {
        return this.chunks.size();
    }

    public Path getChunkPath(int index) {
        return this.chunkPaths.get(index);
    }

    public void putBackMetadata() throws IOException {
        put(this.metadataPath, this.metadata);
    }

    public void putBack(int index) throws IOException {
        put(this.chunkPaths.get(index), this.chunks.get(index));
    }

    /** Like a chunk that is being written, or whose writer was killed. */
    public void putBackHalf(int index) throws IOException {
        put(this.chunkPaths.get(index), new byte[1000]);
    }

    public void putBackAll() throws IOException {
        this.putBackMetadata();
        for (int i = 0; i < this.chunks.size(); i++) {
            this.putBack(i);
        }
    }

    private static void put(Path path, byte[] content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, content);
    }

}
