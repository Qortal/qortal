package org.qortal.test.arbitrary;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.commons.lang3.reflect.MethodUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.qortal.account.PrivateKeyAccount;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.misc.Service;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.data.transaction.RegisterNameTransactionData;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.settings.Settings;
import org.qortal.test.common.ArbitraryUtils;
import org.qortal.test.common.Common;
import org.qortal.test.common.TransactionUtils;
import org.qortal.test.common.transaction.TestTransaction;
import org.qortal.transaction.RegisterNameTransaction;
import org.qortal.utils.Base58;
import org.qortal.utils.FilesystemUtils;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** How a finished build gets to the directory that it is served from. */
public class ArbitraryDataReaderMoveTests extends Common {

    private static final int VIDEO_SIZE = 16 * 1024 * 1024;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private ArbitraryDataReader reader;
    private Path workingPath;
    private Path destination;
    /** Inside the temp directory, like the output of a build */
    private Path ownSource;
    private Path otherSource;

    @Before
    public void beforeTest() throws Exception {
        Common.useDefaultSettings();
        FieldUtils.writeField(Settings.getInstance(), "dataPath", folder.newFolder("data").getPath(), true);
        FieldUtils.writeField(Settings.getInstance(), "tempDataPath", folder.newFolder("temp").getPath(), true);

        reader = createReader();
        destination = reader.getUncompressedPath();
        workingPath = Files.createDirectories(destination.getParent());
        ownSource = folder.getRoot().toPath().resolve("temp/source/data");
        otherSource = folder.getRoot().toPath().resolve("outside/data");
    }

    @After
    public void afterTest() {
        executor.shutdownNow();
    }

    @Test
    public void testOwnDirectoryIsRenamed() throws Exception {
        Path source = createSource(ownSource);
        Map<String, String> expectedContents = contents(source);
        Object expectedFileKey = fileKey(source.resolve("video.mp4"));

        move(source);

        assertEquals(expectedContents, contents(destination));
        assertEquals("The file was copied", expectedFileKey, fileKey(destination.resolve("video.mp4")));
        assertEquals(destination, reader.getFilePath());
        assertEquals(List.of("data"), list(workingPath));
        assertFalse("The empty parent is still there", Files.exists(source.getParent()));
    }

    @Test
    public void testParentWithOtherFilesIsKept() throws Exception {
        Path source = createSource(ownSource);
        Files.writeString(source.resolveSibling("other.txt"), "other");

        move(source);

        assertEquals(List.of("other.txt"), list(source.getParent()));
    }

    @Test
    public void testOtherDirectoryIsCopied() throws Exception {
        Path source = createSource(otherSource);
        Map<String, String> expectedContents = contents(source);

        move(source);

        assertEquals(expectedContents, contents(destination));
        assertEquals("The source was changed", expectedContents, contents(source));
        assertEquals(List.of("data"), list(workingPath));
    }

    @Test
    public void testDestinationIsSource() throws Exception {
        createSource(destination);
        Map<String, String> expectedContents = contents(destination);

        move(destination);

        assertEquals(expectedContents, contents(destination));
        assertEquals(destination, reader.getFilePath());
    }

    @Test
    public void testExistingDestinationIsReplaced() throws Exception {
        for (Path source : List.of(ownSource, otherSource)) {
            Files.createDirectories(destination);
            Files.writeString(destination.resolve("video.mp4"), "old video");
            Files.writeString(destination.resolve("old.txt"), "old");
            createSource(source);
            Map<String, String> expectedContents = contents(source);

            try (InputStream oldVideo = Files.newInputStream(destination.resolve("video.mp4"))) {
                move(source);

                assertEquals(expectedContents, contents(destination));
                assertEquals("old video", new String(oldVideo.readAllBytes()));
            }
        }
    }

    @Test
    public void testDirectoryIsCopiedIfItCannotBeRenamed() throws Exception {
        Path source = createSource(ownSource);
        Map<String, String> expectedContents = contents(source);

        // Clearing the cache of a resource can delete its working directory during a build
        Files.delete(workingPath);
        move(source);

        assertEquals(expectedContents, contents(destination));
        assertEquals(List.of("data"), list(workingPath));
        assertFalse(Files.exists(source.getParent()));
    }

    @Test
    public void testOtherFileSystem() throws Exception {
        Path otherFolder = Files.createTempDirectory(Paths.get("target").toAbsolutePath(), "data");
        try {
            assumeTrue(!Files.getFileStore(otherFolder).equals(Files.getFileStore(workingPath)));
            FieldUtils.writeField(Settings.getInstance(), "dataPath", otherFolder.toString(), true);
            Path source = createSource(otherFolder.resolve("source/data"));
            Map<String, String> expectedContents = contents(source);

            move(source);

            assertEquals(expectedContents, contents(destination));
            assertEquals(List.of("data"), list(workingPath));
            assertFalse(Files.exists(source.getParent()));
        } finally {
            FileUtils.deleteDirectory(otherFolder.toFile());
        }
    }

    @Test
    public void testUnfinishedCopyIsNotReused() throws Exception {
        Path source = createSource(otherSource);
        Map<String, String> expectedContents = contents(source);
        Path unfinishedCopy = Files.createDirectories(workingPath.resolve("copy"));
        Files.writeString(unfinishedCopy.resolve("old.txt"), "old");

        move(source);

        assertEquals(expectedContents, contents(destination));
        assertEquals(List.of("data"), list(workingPath));
    }

    @Test
    public void testFailedCopyDoesNotLookReady() throws Exception {
        Path source = createSource(otherSource);
        Path video = source.resolve("video.mp4");
        video.toFile().setReadable(false);
        assumeTrue(!Files.isReadable(video)); // It still is for root

        try {
            move(source);
            fail("The copy should have failed");
        } catch (InvocationTargetException e) {
            assertTrue(e.getCause() instanceof IOException);
        }

        assertFalse(reader.isCachedDataAvailable());
    }

    @Test
    public void testRenamedDirectoryAppearsInOneStep() throws Exception {
        assertAppearsInOneStep(ownSource);
    }

    @Test
    public void testCopiedDirectoryAppearsInOneStep() throws Exception {
        assertAppearsInOneStep(otherSource);
    }

    @Test
    public void testResourceIsCompleteWhenItLooksReady() throws Exception {
        try (final Repository repository = RepositoryManager.getRepository()) {
            PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");
            String name = "TEST";
            String identifier = "move-test";

            // Register the name to Alice
            RegisterNameTransactionData transactionData = new RegisterNameTransactionData(TestTransaction.generateBase(alice), name, "");
            transactionData.setFee(new RegisterNameTransaction(null, null).getUnitFee(transactionData.getTimestamp()));
            TransactionUtils.signAndMint(repository, transactionData, alice);

            Path video = folder.newFile("video.mp4").toPath();
            Files.write(video, new byte[VIDEO_SIZE]);
            ArbitraryUtils.createAndMintTxn(repository, Base58.encode(alice.getPublicKey()), video, name, identifier,
                    Method.PUT, Service.VIDEO, alice);

            reader = new ArbitraryDataReader(name, ResourceIdType.NAME, Service.VIDEO, identifier);
            reader.loadSynchronously(false);
            assertTrue(reader.isCachedDataAvailable());
            destination = reader.getFilePath();
            long expectedSize = FilesystemUtils.getDirectorySize(destination);
            assertTrue(expectedSize > VIDEO_SIZE);

            // Build it again. Its signature isn't checked now, because the resource was ready a moment ago
            FileUtils.deleteDirectory(destination.toFile());
            Future<Long> sizeWhenReady = watchDestination(new ArbitraryDataReader(name, ResourceIdType.NAME, Service.VIDEO, identifier));
            reader.loadSynchronously(false);

            assertEquals(expectedSize, (long) sizeWhenReady.get(10, TimeUnit.SECONDS));
        }
    }

    private void assertAppearsInOneStep(Path source) throws Exception {
        createSource(source);
        Files.write(source.resolve("video.mp4"), new byte[VIDEO_SIZE]);
        for (int i = 0; i < 200; i++) {
            Files.writeString(source.resolve("subtitles" + i), "subtitles");
        }
        long expectedSize = FilesystemUtils.getDirectorySize(source);

        Future<Long> sizeWhenReady = watchDestination(createReader());
        move(source);

        assertEquals(expectedSize, (long) sizeWhenReady.get(10, TimeUnit.SECONDS));
    }

    /** Returns the size of the destination at the first moment that the resource looks ready. */
    private Future<Long> watchDestination(ArbitraryDataReader watcher) throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        Future<Long> sizeWhenReady = executor.submit(() -> {
            while (!watcher.isCachedDataAvailable() && !Thread.interrupted()) {
                started.countDown();
            }
            return FilesystemUtils.getDirectorySize(destination);
        });
        assertTrue(started.await(10, TimeUnit.SECONDS));
        return sizeWhenReady;
    }

    private static ArbitraryDataReader createReader() throws DataException {
        return new ArbitraryDataReader("signature", ResourceIdType.TRANSACTION_DATA, Service.VIDEO, "test");
    }

    private void move(Path source) throws Exception {
        reader.setFilePath(source);
        MethodUtils.invokeMethod(reader, true, "moveFilePathToFinalDestination");
    }

    private static Path createSource(Path source) throws IOException {
        Files.createDirectories(source.resolve(".qortal"));
        Files.createDirectories(source.resolve("folder/subfolder"));
        Files.createDirectories(source.resolve("empty"));
        Files.writeString(source.resolve(".qortal/cache"), "signature");
        Files.writeString(source.resolve("video.mp4"), "video");
        Files.writeString(source.resolve("folder/subfolder/info.txt"), "info");
        return source;
    }

    private static Map<String, String> contents(Path directory) throws IOException {
        Map<String, String> contents = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.collect(Collectors.toList())) {
                contents.put(directory.relativize(path).toString(), Files.isDirectory(path) ? "directory" : Files.readString(path));
            }
        }
        return contents;
    }

    private static List<String> list(Path directory) {
        return List.of(directory.toFile().list());
    }

    private static Object fileKey(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }

}
