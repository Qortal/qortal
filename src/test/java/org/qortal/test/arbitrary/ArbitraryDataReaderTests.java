package org.qortal.test.arbitrary;

import org.junit.Before;
import org.junit.Test;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.misc.Service;
import org.qortal.crypto.AES;
import org.qortal.repository.DataException;
import org.qortal.test.common.Common;
import org.qortal.utils.Base58;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class ArbitraryDataReaderTests extends Common {

    private static final String ALGORITHM = "AES/CBC/PKCS5Padding";

    @Before
    public void beforeTest() throws DataException {
        Common.useDefaultSettings();
    }

    @Test
    public void testEncryptedZipIsUnpacked() throws Exception {
        ArbitraryDataReader reader = createReader("data/first.txt", "data/second.txt");
        reader.loadSynchronously(true);

        assertEquals("data/first.txt", Files.readString(reader.getFilePath().resolve("first.txt")));
        assertEquals("data/second.txt", Files.readString(reader.getFilePath().resolve("second.txt")));
        assertTrue(reader.isCachedDataAvailable());
    }

    @Test
    public void testPartlyUnpackedDataIsNotServed() throws Exception {
        // The second file can't be unpacked, because its folder already exists as a file.
        // This stands in for anything that stops the unzip half way, such as a full disk.
        ArbitraryDataReader reader = createReader("data/first.txt", "data/first.txt/second.txt");

        try {
            reader.loadSynchronously(true);
            fail("Loading should fail when some of the files couldn't be unpacked");
        } catch (DataException e) {
            // Expected
        }

        assertFalse(reader.isCachedDataAvailable());
        assertFalse(Files.exists(reader.getUncompressedPath()));
    }

    /** Creates a reader for an encrypted zip with the given entries, each containing its own name. */
    private static ArbitraryDataReader createReader(String... entryNames) throws Exception {
        Path tempDir = Files.createTempDirectory("ArbitraryDataReaderTests");
        Path zipPath = tempDir.resolve("data.zip");
        Path encryptedPath = tempDir.resolve("data.encrypted");

        try (ZipOutputStream zipOut = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (String entryName : entryNames) {
                zipOut.putNextEntry(new ZipEntry(entryName));
                zipOut.write(entryName.getBytes(StandardCharsets.UTF_8));
                zipOut.closeEntry();
            }
        }

        SecretKey secretKey = AES.generateKey(256);
        AES.encryptFile(ALGORITHM, secretKey, zipPath.toString(), encryptedPath.toString());

        ArbitraryDataFile arbitraryDataFile = new ArbitraryDataFile(Files.readAllBytes(encryptedPath), null, false);
        arbitraryDataFile.save();

        ArbitraryDataReader reader = new ArbitraryDataReader(arbitraryDataFile.digest58(), ResourceIdType.FILE_HASH,
                Service.ARBITRARY_DATA, null);
        reader.setSecret58(Base58.encode(secretKey.getEncoded()));
        return reader;
    }

}
