package org.qortal.test.api;

import com.google.common.reflect.ClassPath;
import org.eclipse.persistence.jaxb.rs.MOXyJsonProvider;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.qortal.account.PrivateKeyAccount;
import org.qortal.api.resource.TransactionsResource;
import org.qortal.api.resource.TransactionsResource.ConfirmationStatus;
import org.qortal.data.transaction.BaseTransactionData;
import org.qortal.data.transaction.CancelGroupInviteTransactionData;
import org.qortal.data.transaction.GroupInviteTransactionData;
import org.qortal.data.transaction.PublicizeTransactionData;
import org.qortal.data.transaction.TransactionData;
import org.qortal.data.transaction.TransferPrivsTransactionData;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.test.common.ApiCommon;
import org.qortal.test.common.Common;
import org.qortal.test.common.TransactionUtils;
import org.qortal.test.common.transaction.TestTransaction;
import org.qortal.transaction.Transaction.TransactionType;
import org.qortal.utils.Base58;

import javax.ws.rs.core.GenericType;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.MultivaluedHashMap;
import javax.xml.bind.annotation.XmlSeeAlso;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Checks the JSON of transactions where the API returns them as TransactionData, such as /transactions/search. */
public class TransactionJsonTests extends ApiCommon {

	private static final int DEV_GROUP_ID = 1;

	private TransactionsResource transactionsResource;

	@Before
	public void buildResource() {
		this.transactionsResource = (TransactionsResource) ApiCommon.buildResource(TransactionsResource.class);
	}

	/** Admins who vote on cancelling an invite need to see the group and the invitee. */
	@Test
	public void testPendingAndFoundCancelGroupInvite() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");

			TransactionUtils.signAndMint(repository, new GroupInviteTransactionData(
					TestTransaction.generateBase(alice), DEV_GROUP_ID, bobAddress, 3600), alice);

			// The dev group is owned by the null account, so this waits for the approval of its admins
			TransactionData cancelInvite = new CancelGroupInviteTransactionData(
					TestTransaction.generateBase(alice, DEV_GROUP_ID), DEV_GROUP_ID, bobAddress);
			TransactionUtils.signAndMint(repository, cancelInvite, alice);

			List<TransactionData> pending = this.transactionsResource.getPendingTransactions(DEV_GROUP_ID, null, null, null);
			List<TransactionData> found = this.transactionsResource.searchTransactions(null, null, null,
					List.of(TransactionType.CANCEL_GROUP_INVITE), null, ConfirmationStatus.CONFIRMED, null, null, null);

			for (List<TransactionData> transactions : Arrays.asList(pending, found)) {
				JSONArray json = toJson(transactions);
				assertEquals(1, json.length());

				JSONObject transaction = json.getJSONObject(0);
				assertEquals("CANCEL_GROUP_INVITE", transaction.getString("type"));
				assertEquals("PENDING", transaction.getString("approvalStatus"));
				assertEquals(Base58.encode(cancelInvite.getSignature()), transaction.getString("signature"));
				assertEquals(Base58.encode(alice.getPublicKey()), transaction.optString("adminPublicKey"));
				assertEquals(DEV_GROUP_ID, transaction.optInt("groupId"));
				assertEquals(bobAddress, transaction.optString("invitee"));
			}
		}
	}

	/** The fields of a transaction type are there, but not what is only kept to undo the transaction. */
	@Test
	public void testFieldsOfTransactionsInList() throws Exception {
		BaseTransactionData base = new BaseTransactionData(1L, 0, new byte[64],
				Common.getTestAccount(null, "alice").getPublicKey(), 1L, new byte[64]);

		JSONArray json = toJson(Arrays.asList(
				new CancelGroupInviteTransactionData(base, DEV_GROUP_ID, bobAddress, new byte[64]),
				new PublicizeTransactionData(base, 123),
				new TransferPrivsTransactionData(base, bobAddress, 1, 2, 3, 4)));

		assertFields(json.getJSONObject(0), "CANCEL_GROUP_INVITE", "adminPublicKey", "groupId", "invitee");
		assertFields(json.getJSONObject(1), "PUBLICIZE", "senderPublicKey", "nonce");
		assertFields(json.getJSONObject(2), "TRANSFER_PRIVS", "senderPublicKey", "recipient");
		assertEquals(123, json.getJSONObject(1).getInt("nonce"));
		assertEquals(bobAddress, json.getJSONObject(2).getString("recipient"));
	}

	/** A transaction type that isn't in the list has only the common fields in the API's JSON. */
	@Test
	public void testAllTransactionDataClassesAreListed() throws Exception {
		List<?> listed = Arrays.asList(TransactionData.class.getAnnotation(XmlSeeAlso.class).value());
		List<String> missing = new ArrayList<>();
		int count = 0;

		for (ClassPath.ClassInfo classInfo : ClassPath.from(TransactionData.class.getClassLoader())
				.getTopLevelClasses(TransactionData.class.getPackage().getName())) {
			Class<?> clazz = classInfo.load();
			if (clazz.getSuperclass() != TransactionData.class || clazz == BaseTransactionData.class)
				continue;

			++count;
			if (!listed.contains(clazz))
				missing.add(clazz.getSimpleName());
		}

		assertTrue("No transaction data classes found", count > 0);
		assertEquals("Missing from @XmlSeeAlso of TransactionData", Collections.emptyList(), missing);
	}

	private static void assertFields(JSONObject transaction, String type, String... ownFields) {
		Set<String> expected = new HashSet<>(Arrays.asList("type", "timestamp", "reference", "fee", "signature", "txGroupId", "creatorAddress"));
		expected.addAll(Arrays.asList(ownFields));

		assertEquals(type, transaction.getString("type"));
		assertEquals(type, expected, transaction.keySet());
	}

	/** Uses MOXy's JSON provider, as the API does for its responses. */
	private static JSONArray toJson(List<TransactionData> transactions) throws IOException {
		ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
		new MOXyJsonProvider().writeTo(transactions, List.class, new GenericType<List<TransactionData>>() { }.getType(),
				new Annotation[0], MediaType.APPLICATION_JSON_TYPE, new MultivaluedHashMap<>(), outputStream);

		return new JSONArray(outputStream.toString(StandardCharsets.UTF_8));
	}

}
