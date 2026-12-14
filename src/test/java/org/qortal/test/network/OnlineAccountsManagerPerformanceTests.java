package org.qortal.test.network;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.apache.commons.lang3.reflect.MethodUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.qortal.controller.OnlineAccountsManager;
import org.qortal.data.network.OnlineAccountData;
import org.qortal.transform.Transformer;

import java.security.Security;
import java.util.*;

import static org.junit.Assert.*;

public class OnlineAccountsManagerPerformanceTests {

    static {
        System.setProperty("java.util.logging.manager", "org.apache.logging.log4j.jul.LogManager");
        Security.insertProviderAt(new BouncyCastleProvider(), 0);
        Security.insertProviderAt(new BouncyCastleJsseProvider(), 1);
    }

    private static final long TEST_TIMESTAMP = 1_700_000_000_000L;

    @Before
    public void setUp() throws Exception {
        clearCaches();
    }

    @After
    public void tearDown() throws Exception {
        clearCaches();
    }

    @SuppressWarnings("unchecked")
    private static void clearCaches() throws Exception {
        OnlineAccountsManager manager = OnlineAccountsManager.getInstance();
        ((Map<?, ?>) FieldUtils.readField(manager, "currentOnlineAccounts", true)).clear();
        ((Map<?, ?>) FieldUtils.readField(manager, "currentOnlineAccountsHashes", true)).clear();
        Object queue = FieldUtils.readField(manager, "onlineAccountsImportQueue", true);
        if (queue instanceof Collection<?>) {
            ((Collection<?>) queue).clear();
        } else if (queue instanceof Map<?, ?>) {
            ((Map<?, ?>) queue).clear();
        }
    }

    private static List<OnlineAccountData> generateAccounts(int count, long timestamp, long seed) {
        Random random = new Random(seed);
        List<OnlineAccountData> accounts = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] pubKey = new byte[Transformer.PUBLIC_KEY_LENGTH];
            random.nextBytes(pubKey);
            // Guarantee coverage across all 256 leading-byte buckets
            pubKey[0] = (byte) (i & 0xFF);

            byte[] signature = new byte[Transformer.SIGNATURE_LENGTH];
            random.nextBytes(signature);

            accounts.add(new OnlineAccountData(timestamp, signature, pubKey, i + 1));
        }
        return accounts;
    }

    private static Map<Byte, byte[]> referenceHashes(Collection<OnlineAccountData> accounts) {
        Map<Byte, byte[]> hashes = new HashMap<>();
        for (OnlineAccountData account : accounts) {
            byte leadingByte = account.getPublicKey()[0];
            hashes.compute(leadingByte, (k, v) -> OnlineAccountsManager.xorByteArrayInPlace(v, account.getPublicKey()));
        }
        return hashes;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testAddAccountsHashRebuildAccuracyAndThroughput() throws Exception {
        final int accountCount = 3500;
        List<OnlineAccountData> batch = generateAccounts(accountCount, TEST_TIMESTAMP, 42L);
        OnlineAccountsManager manager = OnlineAccountsManager.getInstance();

        long startNanos = System.nanoTime();
        boolean changed = (Boolean) MethodUtils.invokeMethod(manager, true, "addAccounts", batch);
        long elapsedNanos = System.nanoTime() - startNanos;

        assertTrue(changed);
        List<OnlineAccountData> stored = manager.getOnlineAccounts(TEST_TIMESTAMP);
        assertEquals(accountCount, stored.size());

        // Re-adding identical batch should be a no-op
        boolean changedAgain = (Boolean) MethodUtils.invokeMethod(manager, true, "addAccounts", batch);
        assertFalse(changedAgain);

        // Verify all 256 leading-byte XOR hashes match the reference calculation byte-for-byte
        Map<Long, Map<Byte, byte[]>> hashesByTimestamp =
                (Map<Long, Map<Byte, byte[]>>) FieldUtils.readField(manager, "currentOnlineAccountsHashes", true);
        Map<Byte, byte[]> actualHashes = hashesByTimestamp.get(TEST_TIMESTAMP);
        Map<Byte, byte[]> expectedHashes = referenceHashes(batch);

        assertNotNull(actualHashes);
        assertEquals(expectedHashes.size(), actualHashes.size());
        for (Map.Entry<Byte, byte[]> entry : expectedHashes.entrySet()) {
            assertArrayEquals("Hash mismatch for leading byte " + entry.getKey(),
                    entry.getValue(), actualHashes.get(entry.getKey()));
        }

        // Verify removeKnown removes all known accounts and retains unknown ones
        Set<OnlineAccountData> blockAccounts = new HashSet<>(batch);
        OnlineAccountData unknownAccount = generateAccounts(1, TEST_TIMESTAMP, 999L).get(0);
        blockAccounts.add(unknownAccount);

        manager.removeKnown(blockAccounts, TEST_TIMESTAMP);
        assertEquals(1, blockAccounts.size());
        assertTrue(blockAccounts.contains(unknownAccount));

        System.out.printf("addAccounts(%d accounts, 256 leading-byte buckets) elapsed: %.2f ms%n",
                accountCount, elapsedNanos / 1_000_000.0);
    }

    @Test
    public void testSuperiorNonceReplacementAndRemoval() throws Exception {
        OnlineAccountsManager manager = OnlineAccountsManager.getInstance();
        byte[] pubKey = new byte[Transformer.PUBLIC_KEY_LENGTH];
        pubKey[0] = 0x2A;
        pubKey[1] = 0x07;
        byte[] sig1 = new byte[Transformer.SIGNATURE_LENGTH];
        sig1[0] = 1;
        byte[] sig2 = new byte[Transformer.SIGNATURE_LENGTH];
        sig2[0] = 2;

        OnlineAccountData inferior = new OnlineAccountData(TEST_TIMESTAMP, sig1, pubKey, null);
        OnlineAccountData superior = new OnlineAccountData(TEST_TIMESTAMP, sig2, pubKey, 42);

        assertTrue((Boolean) MethodUtils.invokeMethod(manager, true, "addAccounts", Collections.singletonList(inferior)));
        assertTrue((Boolean) MethodUtils.invokeMethod(manager, true, "addAccounts", Collections.singletonList(superior)));

        List<OnlineAccountData> stored = manager.getOnlineAccounts(TEST_TIMESTAMP);
        assertEquals(1, stored.size());
        assertEquals(Integer.valueOf(42), stored.get(0).getNonce());

        MethodUtils.invokeMethod(manager, true, "removeCurrentOnlineAccount", superior);
        assertTrue(manager.getOnlineAccounts(TEST_TIMESTAMP).isEmpty());
    }
}
