package org.qortal.test.arbitrary;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.Before;
import org.junit.Test;
import org.qortal.account.PrivateKeyAccount;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataResource;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryDataManager;
import org.qortal.data.arbitrary.ArbitraryResourceStatus;
import org.qortal.data.arbitrary.ArbitraryResourceStatus.Status;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.data.transaction.RegisterNameTransactionData;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.test.common.ArbitraryUtils;
import org.qortal.test.common.Common;
import org.qortal.test.common.TransactionUtils;
import org.qortal.test.common.transaction.TestTransaction;
import org.qortal.transaction.RegisterNameTransaction;
import org.qortal.utils.Base58;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class ArbitraryDataResourceStatusTests extends Common {

    private static final String NAME = "TEST";
    private static final String IDENTIFIER = "test_identifier";
    private static final Service SERVICE = Service.ARBITRARY_DATA;

    @Before
    public void beforeTest() throws DataException, IllegalAccessException {
        Common.useDefaultSettings();

        // Set difficulty to 1 to speed up the tests
        FieldUtils.writeField(ArbitraryDataManager.getInstance(), "powDifficulty", 1, true);
    }

    @Test
    public void testStatusWithAllChunks() throws DataException, IOException {
        try (final Repository repository = RepositoryManager.getRepository()) {
            ArbitraryDataFile arbitraryDataFile = this.publish(repository);

            ArbitraryResourceStatus status = this.getStatus(repository);
            assertEquals(Status.DOWNLOADED, status.getStatus());
            assertEquals(Integer.valueOf(arbitraryDataFile.fileCount()), status.getTotalChunkCount());
        }
    }

    @Test
    public void testStatusWithUnreadableMetadata() throws DataException, IOException {
        try (final Repository repository = RepositoryManager.getRepository()) {
            ArbitraryDataFile arbitraryDataFile = this.publish(repository);

            // Neither the data nor a readable list of its chunks is there any more
            assertTrue(arbitraryDataFile.deleteAllChunks());
            Files.deleteIfExists(arbitraryDataFile.getFilePath());
            Files.write(arbitraryDataFile.getMetadataFile().getFilePath(), new byte[0]);

            assertNotSame(Status.DOWNLOADED, this.getStatus(repository).getStatus());
        }
    }

    private ArbitraryDataFile publish(Repository repository) throws DataException, IOException {
        PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");

        RegisterNameTransactionData transactionData = new RegisterNameTransactionData(TestTransaction.generateBase(alice), NAME, "");
        transactionData.setFee(new RegisterNameTransaction(null, null).getUnitFee(transactionData.getTimestamp()));
        TransactionUtils.signAndMint(repository, transactionData, alice);

        Path path = ArbitraryUtils.generateRandomDataPath(1000);
        return ArbitraryUtils.createAndMintTxn(repository, Base58.encode(alice.getPublicKey()), path, NAME, IDENTIFIER,
                Method.PUT, SERVICE, alice, 100);
    }

    private ArbitraryResourceStatus getStatus(Repository repository) {
        return new ArbitraryDataResource(NAME, ResourceIdType.NAME, SERVICE, IDENTIFIER).getStatus(repository);
    }

}
