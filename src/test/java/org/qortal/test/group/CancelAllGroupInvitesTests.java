package org.qortal.test.group;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.eclipse.persistence.jaxb.JAXBContextFactory;
import org.eclipse.persistence.jaxb.MarshallerProperties;
import org.eclipse.persistence.jaxb.UnmarshallerProperties;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.qortal.account.PrivateKeyAccount;
import org.qortal.api.ApiError;
import org.qortal.api.ApiException;
import org.qortal.api.resource.GroupsResource;
import org.qortal.asset.Asset;
import org.qortal.block.Block;
import org.qortal.block.BlockChain;
import org.qortal.data.group.GroupInviteData;
import org.qortal.data.transaction.AddGroupAdminTransactionData;
import org.qortal.data.transaction.BaseTransactionData;
import org.qortal.data.transaction.CancelAllGroupInvitesTransactionData;
import org.qortal.data.transaction.CreateGroupTransactionData;
import org.qortal.data.transaction.GroupInviteTransactionData;
import org.qortal.data.transaction.JoinGroupTransactionData;
import org.qortal.data.transaction.RemoveGroupAdminTransactionData;
import org.qortal.data.transaction.TransactionData;
import org.qortal.data.transaction.UpdateGroupTransactionData;
import org.qortal.group.Group;
import org.qortal.group.Group.ApprovalThreshold;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.repository.hsqldb.HSQLDBDatabaseUpdates;
import org.qortal.test.common.ApiCommon;
import org.qortal.test.common.BlockUtils;
import org.qortal.test.common.Common;
import org.qortal.test.common.GroupUtils;
import org.qortal.test.common.TransactionUtils;
import org.qortal.test.common.transaction.TestTransaction;
import org.qortal.transaction.Transaction;
import org.qortal.transaction.Transaction.ApprovalStatus;
import org.qortal.transaction.Transaction.ValidationResult;
import org.qortal.transform.transaction.TransactionTransformer;
import org.qortal.utils.Amounts;
import org.qortal.utils.Base58;

import javax.xml.bind.JAXBContext;
import javax.xml.bind.JAXBElement;
import javax.xml.bind.JAXBException;
import javax.xml.bind.Marshaller;
import javax.xml.bind.Unmarshaller;
import javax.xml.namespace.QName;
import javax.xml.transform.stream.StreamSource;
import java.io.StringReader;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class CancelAllGroupInvitesTests extends Common {

	private static final long NEVER = 9999999999999L;

	private long originalTrigger;

	@Before
	public void beforeTest() throws Exception {
		Common.useDefaultSettings();
		this.originalTrigger = setTrigger(null);
	}

	@After
	public void afterTest() throws Exception {
		setTrigger(this.originalTrigger);
		Common.orphanCheck();
	}

	@Test
	public void testCancelAll() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);
			int otherGroupId = createGroup(repository);
			addAdmin(repository, groupId, "bob");

			// Invites from different admins, with and without expiry
			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			invite(repository, "bob", groupId, Group.NO_GROUP, "dilbert", 3600);
			invite(repository, "alice", otherGroupId, Group.NO_GROUP, "chloe", 0);
			List<String> invites = describeInvites(repository, groupId);
			List<String> otherInvites = describeInvites(repository, otherGroupId);
			assertEquals(2, invites.size());

			// Any admin can cancel them all
			byte[] signature = cancelAll(repository, "bob", groupId, Group.NO_GROUP);
			assertEquals(ApprovalStatus.NOT_REQUIRED, GroupUtils.getApprovalStatus(repository, signature));
			assertEquals(0, describeInvites(repository, groupId).size());
			assertEquals("other group's invites should be kept", otherInvites, describeInvites(repository, otherGroupId));
			assertEquals(ValidationResult.INVITE_UNKNOWN, validate(repository, "bob", groupId, Group.NO_GROUP));

			// Chloe is no longer invited so only makes a join request
			TransactionData joinData = new JoinGroupTransactionData(TestTransaction.generateBase(Common.getTestAccount(repository, "chloe")), groupId);
			TransactionUtils.signAndMint(repository, joinData, Common.getTestAccount(repository, "chloe"));
			assertFalse(isMember(repository, "chloe", groupId));
			BlockUtils.orphanLastBlock(repository);
			TransactionUtils.deleteUnconfirmedTransactions(repository);

			// Same invites again after orphaning, and again after repeating both
			for (int i = 0; i < 2; ++i) {
				BlockUtils.orphanLastBlock(repository);
				assertEquals(invites, describeInvites(repository, groupId));
				assertEquals(otherInvites, describeInvites(repository, otherGroupId));
				assertEquals("references should be cleared", 0, countInviteReferences(repository, signature));

				// Unconfirmed transaction is included again
				BlockUtils.mintBlock(repository);
				assertEquals(0, describeInvites(repository, groupId).size());
				assertEquals(2, countInviteReferences(repository, signature));
			}

			// Restored invite works
			BlockUtils.orphanLastBlock(repository);
			TransactionUtils.deleteUnconfirmedTransactions(repository);
			GroupUtils.joinGroup(repository, "chloe", groupId);
			assertTrue(isMember(repository, "chloe", groupId));
		}
	}

	@Test
	public void testInvalid() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);

			assertEquals(ValidationResult.INVITE_UNKNOWN, validate(repository, "alice", groupId, Group.NO_GROUP));

			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			assertEquals(ValidationResult.OK, validate(repository, "alice", groupId, Group.NO_GROUP));
			assertEquals(ValidationResult.NOT_GROUP_ADMIN, validate(repository, "bob", groupId, Group.NO_GROUP));
			assertEquals(ValidationResult.NOT_GROUP_ADMIN, validate(repository, "chloe", groupId, Group.NO_GROUP));
			assertEquals(ValidationResult.GROUP_DOES_NOT_EXIST, validate(repository, "alice", 999, Group.NO_GROUP));

			// While group has an owner, no group is asked for approval, not even itself
			assertEquals(ValidationResult.GROUP_APPROVAL_REQUIRED, validate(repository, "alice", groupId, groupId));
			assertEquals(ValidationResult.GROUP_APPROVAL_REQUIRED, validate(repository, "alice", groupId, createGroup(repository)));

			PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");
			BaseTransactionData base = new BaseTransactionData(System.currentTimeMillis(), Group.NO_GROUP, alice.getLastReference(), alice.getPublicKey(),
					alice.getConfirmedBalance(Asset.QORT) + 1, null);
			assertEquals(ValidationResult.NO_BALANCE, Transaction.fromData(repository, new CancelAllGroupInvitesTransactionData(base, groupId)).isValid());
		}
	}

	@Test
	public void testBeforeFeatureTrigger() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);
			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			TransactionData transactionData = build(repository, "alice", groupId, Group.NO_GROUP);

			setTrigger(transactionData.getTimestamp() + 1);
			assertEquals(ValidationResult.NOT_YET_RELEASED, Transaction.fromData(repository, transactionData).isValid());
			setTrigger(transactionData.getTimestamp());
			assertEquals(ValidationResult.OK, Transaction.fromData(repository, transactionData).isValid());

			// Not even into the unconfirmed pile
			setTrigger(NEVER);
			assertEquals(ValidationResult.NOT_YET_RELEASED, TransactionUtils.signAndImport(repository, transactionData, Common.getTestAccount(repository, "alice")));
		}
	}

	@Test
	public void testNullOwnedGroup() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);
			int otherGroupId = createGroup(repository);
			addAdmin(repository, groupId, "bob");
			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			giveToNullAccount(repository, groupId);

			// Can only be decided by the group itself
			assertEquals(ValidationResult.GROUP_APPROVAL_REQUIRED, validate(repository, "alice", groupId, Group.NO_GROUP));
			assertEquals(ValidationResult.GROUP_APPROVAL_REQUIRED, validate(repository, "alice", groupId, otherGroupId));

			byte[] signature = cancelAll(repository, "alice", groupId, groupId);
			assertEquals(ApprovalStatus.PENDING, GroupUtils.getApprovalStatus(repository, signature));

			// Another invite while waiting
			byte[] inviteSignature = invite(repository, "bob", groupId, groupId, "dilbert", 0);
			approve(repository, inviteSignature, "alice", "bob");
			List<String> invites = describeInvites(repository, groupId);
			assertEquals(2, invites.size());

			// 40% of 3 admins, including null account, is 2
			approve(repository, signature, "alice");
			assertEquals(ApprovalStatus.PENDING, GroupUtils.getApprovalStatus(repository, signature));
			assertEquals(invites, describeInvites(repository, groupId));

			approve(repository, signature, "bob");
			assertEquals(ApprovalStatus.APPROVED, GroupUtils.getApprovalStatus(repository, signature));
			assertEquals(0, describeInvites(repository, groupId).size());

			// Undo decision
			BlockUtils.orphanLastBlock(repository);
			assertEquals(ApprovalStatus.PENDING, GroupUtils.getApprovalStatus(repository, signature));
			assertEquals(invites, describeInvites(repository, groupId));

			// Decide again
			BlockUtils.mintBlock(repository);
			assertEquals(ApprovalStatus.APPROVED, GroupUtils.getApprovalStatus(repository, signature));
			assertEquals(0, describeInvites(repository, groupId).size());
		}
	}

	@Test
	public void testAdminRemovedWhileWaiting() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);
			addAdmin(repository, groupId, "bob");
			addAdmin(repository, groupId, "dilbert");
			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			giveToNullAccount(repository, groupId);

			byte[] signature = cancelAll(repository, "bob", groupId, groupId);

			PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");
			TransactionData removeData = new RemoveGroupAdminTransactionData(TestTransaction.generateBase(alice, groupId), groupId, Common.getTestAccount(repository, "bob").getAddress());
			TransactionUtils.signAndMint(repository, removeData, alice);
			approve(repository, removeData.getSignature(), "alice", "dilbert");
			assertFalse(isAdmin(repository, "bob", groupId));

			approve(repository, signature, "alice", "dilbert");
			assertEquals(ApprovalStatus.INVALID, GroupUtils.getApprovalStatus(repository, signature));
			assertEquals(1, describeInvites(repository, groupId).size());
		}
	}

	@Test
	public void testSentBeforeGivenToNullAccount() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);
			addAdmin(repository, groupId, "bob");
			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			List<String> invites = describeInvites(repository, groupId);

			// Both wait for the same block, and group is given away first
			TransactionUtils.signAndImportValid(repository, buildGiveToNullAccount(repository, groupId), Common.getTestAccount(repository, "alice"));
			TransactionData transactionData = build(repository, "bob", groupId, Group.NO_GROUP);
			TransactionUtils.signAndImportValid(repository, transactionData, Common.getTestAccount(repository, "bob"));
			BlockUtils.mintBlock(repository);

			assertEquals(Group.NULL_OWNER_ADDRESS, repository.getGroupRepository().getOwner(groupId));
			assertNull("shouldn't be in block", repository.getTransactionRepository().fromSignature(transactionData.getSignature()).getBlockHeight());
			assertEquals(ValidationResult.GROUP_APPROVAL_REQUIRED, Transaction.fromData(repository, transactionData).isValid());
			assertEquals(invites, describeInvites(repository, groupId));
			TransactionUtils.deleteUnconfirmedTransactions(repository);
		}
	}

	@Test
	public void testInSameBlockAsGivenToNullAccount() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);
			addAdmin(repository, groupId, "bob");
			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			List<String> invites = describeInvites(repository, groupId);

			// Without a group's approval, block is invalid
			Block block = buildBlockAfterGivenToNullAccount(repository, groupId, build(repository, "bob", groupId, Group.NO_GROUP));
			assertEquals(Block.ValidationResult.TRANSACTION_INVALID, block.isValid());
			repository.discardChanges();

			// Otherwise group decides
			TransactionData transactionData = build(repository, "bob", groupId, groupId);
			block = buildBlockAfterGivenToNullAccount(repository, groupId, transactionData);
			assertEquals(Block.ValidationResult.OK, block.isValid());
			for (Transaction transaction : block.getTransactions())
				repository.getTransactionRepository().save(transaction.getTransactionData());
			block.process();
			repository.saveChanges();

			assertEquals(Group.NULL_OWNER_ADDRESS, repository.getGroupRepository().getOwner(groupId));
			assertEquals(ApprovalStatus.PENDING, GroupUtils.getApprovalStatus(repository, transactionData.getSignature()));
			assertEquals(invites, describeInvites(repository, groupId));

			approve(repository, transactionData.getSignature(), "alice", "bob");
			assertEquals(ApprovalStatus.APPROVED, GroupUtils.getApprovalStatus(repository, transactionData.getSignature()));
			assertEquals(0, describeInvites(repository, groupId).size());
		}
	}

	@Test
	public void testSerialization() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			TransactionData transactionData = build(repository, "alice", 123, 45);
			Transaction.fromData(repository, transactionData).sign(Common.getTestAccount(repository, "alice"));

			byte[] bytes = TransactionTransformer.toBytes(transactionData);
			assertEquals(TransactionTransformer.getDataLength(transactionData), bytes.length);

			TransactionData parsed = TransactionTransformer.fromBytes(bytes);
			assertEquals(123, ((CancelAllGroupInvitesTransactionData) parsed).getGroupId());
			assertEquals(45, parsed.getTxGroupId());
			assertArrayEquals(bytes, TransactionTransformer.toBytes(parsed));
			assertTrue(Transaction.fromData(repository, parsed).isSignatureValid());
		}
	}

	@Test
	public void testApi() throws Exception {
		try (final Repository repository = RepositoryManager.getRepository()) {
			int groupId = createGroup(repository);
			invite(repository, "alice", groupId, Group.NO_GROUP, "chloe", 0);
			TransactionData transactionData = build(repository, "alice", groupId, Group.NO_GROUP);

			// Request in the form that wallets send
			String json = String.format("{ \"timestamp\": %d, \"reference\": \"%s\", \"fee\": \"%s\", \"txGroupId\": 0, \"adminPublicKey\": \"%s\", \"groupId\": %d }",
					transactionData.getTimestamp(), Base58.encode(transactionData.getReference()), Amounts.prettyAmount(transactionData.getFee()),
					Base58.encode(transactionData.getCreatorPublicKey()), groupId);
			Unmarshaller unmarshaller = createJsonContext(CancelAllGroupInvitesTransactionData.class).createUnmarshaller();
			unmarshaller.setProperty(UnmarshallerProperties.MEDIA_TYPE, "application/json");
			unmarshaller.setProperty(UnmarshallerProperties.JSON_INCLUDE_ROOT, false);
			CancelAllGroupInvitesTransactionData request = unmarshaller.unmarshal(new StreamSource(new StringReader(json)), CancelAllGroupInvitesTransactionData.class).getValue();

			GroupsResource groupsResource = (GroupsResource) ApiCommon.buildResource(GroupsResource.class);
			byte[] unsignedBytes = Base58.decode(groupsResource.cancelAllGroupInvites(request));
			assertArrayEquals(TransactionTransformer.toBytes(transactionData), unsignedBytes);

			try {
				groupsResource.cancelAllGroupInvites((CancelAllGroupInvitesTransactionData) build(repository, "bob", groupId, Group.NO_GROUP));
				fail("bob isn't an admin");
			} catch (ApiException e) {
				assertEquals(ApiError.TRANSACTION_INVALID, ApiError.fromCode(e.error));
			}

			// Admins need to see which group they vote on, also in lists of transactions
			transactionData = repository.getTransactionRepository().fromSignature(cancelAll(repository, "alice", groupId, Group.NO_GROUP));
			Marshaller marshaller = createJsonContext(TransactionData.class).createMarshaller();
			marshaller.setProperty(MarshallerProperties.MEDIA_TYPE, "application/json");
			marshaller.setProperty(MarshallerProperties.JSON_INCLUDE_ROOT, false);
			StringWriter writer = new StringWriter();
			marshaller.marshal(new JAXBElement<>(new QName("transaction"), TransactionData.class, transactionData), writer);
			assertTrue(writer.toString(), writer.toString().contains("\"type\":\"CANCEL_ALL_GROUP_INVITES\""));
			assertTrue(writer.toString(), writer.toString().contains("\"groupId\":" + groupId));
			assertFalse(writer.toString(), writer.toString().contains("inviteReferences"));
		}
	}

	@Test
	public void testDatabaseUpdate() throws Exception {
		try (final Connection connection = DriverManager.getConnection("jdbc:hsqldb:mem:cancel-all-group-invites", "SA", "");
				final Statement stmt = connection.createStatement()) {
			connection.setAutoCommit(false);
			HSQLDBDatabaseUpdates.updateDatabase(connection);

			// Back to how it was before
			stmt.execute("DROP TABLE CancelledGroupInvites");
			stmt.execute("DROP TABLE CancelAllGroupInvitesTransactions");
			stmt.execute("UPDATE DatabaseInfo SET version = 55");
			connection.commit();

			HSQLDBDatabaseUpdates.updateDatabase(connection);

			stmt.executeQuery("SELECT signature, admin, group_id FROM CancelAllGroupInvitesTransactions").close();
			stmt.executeQuery("SELECT signature, invite_reference FROM CancelledGroupInvites").close();
			stmt.execute("SHUTDOWN");
		}
	}

	// Utility methods

	/** Sets feature trigger, unless null, and returns previous value. */
	@SuppressWarnings("unchecked")
	private static long setTrigger(Long timestamp) throws IllegalAccessException {
		Map<String, Long> featureTriggers = (Map<String, Long>) FieldUtils.readField(BlockChain.getInstance(), "featureTriggers", true);
		String name = BlockChain.FeatureTrigger.cancelAllGroupInvitesTimestamp.name();
		long previous = featureTriggers.get(name);
		if (timestamp != null)
			featureTriggers.put(name, timestamp);
		return previous;
	}

	private static JAXBContext createJsonContext(Class<?> type) throws JAXBException {
		return JAXBContextFactory.createContext(new Class[] { type }, null);
	}

	private static List<String> describeInvites(Repository repository, int groupId) throws DataException {
		return repository.getGroupRepository().getInvitesByGroupId(groupId).stream().map(CancelAllGroupInvitesTests::describe).collect(Collectors.toList());
	}

	private static int countInviteReferences(Repository repository, byte[] signature) throws DataException {
		return ((CancelAllGroupInvitesTransactionData) repository.getTransactionRepository().fromSignature(signature)).getInviteReferences().size();
	}

	private static boolean isMember(Repository repository, String name, int groupId) throws DataException {
		return repository.getGroupRepository().memberExists(groupId, Common.getTestAccount(repository, name).getAddress());
	}

	private static boolean isAdmin(Repository repository, String name, int groupId) throws DataException {
		return repository.getGroupRepository().adminExists(groupId, Common.getTestAccount(repository, name).getAddress());
	}

	private static String describe(GroupInviteData invite) {
		return String.join(" ", invite.getInviter(), invite.getInvitee(), String.valueOf(invite.getExpiry()), Base58.encode(invite.getReference()));
	}

	private static TransactionData build(Repository repository, String admin, int groupId, int txGroupId) throws DataException {
		return new CancelAllGroupInvitesTransactionData(TestTransaction.generateBase(Common.getTestAccount(repository, admin), txGroupId), groupId);
	}

	private static ValidationResult validate(Repository repository, String admin, int groupId, int txGroupId) throws DataException {
		return Transaction.fromData(repository, build(repository, admin, groupId, txGroupId)).isValid();
	}

	private static byte[] cancelAll(Repository repository, String admin, int groupId, int txGroupId) throws DataException {
		TransactionData transactionData = build(repository, admin, groupId, txGroupId);
		TransactionUtils.signAndMint(repository, transactionData, Common.getTestAccount(repository, admin));
		return transactionData.getSignature();
	}

	private static byte[] invite(Repository repository, String admin, int groupId, int txGroupId, String invitee, int timeToLive) throws DataException {
		PrivateKeyAccount account = Common.getTestAccount(repository, admin);
		TransactionData transactionData = new GroupInviteTransactionData(TestTransaction.generateBase(account, txGroupId), groupId, Common.getTestAccount(repository, invitee).getAddress(), timeToLive);
		TransactionUtils.signAndMint(repository, transactionData, account);
		return transactionData.getSignature();
	}

	/** Mints approvals, each with another block because decisions only count approvals from previous blocks. */
	private static void approve(Repository repository, byte[] pendingSignature, String... admins) throws DataException {
		for (String admin : admins) {
			GroupUtils.approveTransaction(repository, admin, pendingSignature, true);
			BlockUtils.mintBlock(repository);
		}
	}

	/** Creates closed group owned by alice. */
	private static int createGroup(Repository repository) throws DataException {
		PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");
		String groupName = "invite group " + System.nanoTime();
		TransactionUtils.signAndMint(repository, new CreateGroupTransactionData(TestTransaction.generateBase(alice), groupName, "description", false, ApprovalThreshold.PCT40, 0, 50), alice);
		return repository.getGroupRepository().fromGroupName(groupName).getGroupId();
	}

	private static void addAdmin(Repository repository, int groupId, String name) throws DataException {
		PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");
		invite(repository, "alice", groupId, Group.NO_GROUP, name, 0);
		GroupUtils.joinGroup(repository, name, groupId);
		TransactionUtils.signAndMint(repository, new AddGroupAdminTransactionData(TestTransaction.generateBase(alice), groupId, Common.getTestAccount(repository, name).getAddress()), alice);
	}

	private static TransactionData buildGiveToNullAccount(Repository repository, int groupId) throws DataException {
		PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");
		return new UpdateGroupTransactionData(TestTransaction.generateBase(alice), groupId, Group.NULL_OWNER_ADDRESS, "description", false, ApprovalThreshold.PCT40, 0, 50);
	}

	private static void giveToNullAccount(Repository repository, int groupId) throws DataException {
		TransactionUtils.signAndMint(repository, buildGiveToNullAccount(repository, groupId), Common.getTestAccount(repository, "alice"));
	}

	/** Builds signed block in which alice gives group to null account, followed by bob's transaction. */
	private static Block buildBlockAfterGivenToNullAccount(Repository repository, int groupId, TransactionData transactionData) throws DataException {
		TransactionData giveData = buildGiveToNullAccount(repository, groupId);
		giveData.setTimestamp(transactionData.getTimestamp() - 1);
		Transaction.fromData(repository, giveData).sign(Common.getTestAccount(repository, "alice"));
		Transaction.fromData(repository, transactionData).sign(Common.getTestAccount(repository, "bob"));

		Block block = Block.mint(repository, repository.getBlockRepository().getLastBlock(), Common.getTestAccount(repository, "alice-reward-share"));
		for (TransactionData blockTransactionData : Arrays.asList(giveData, transactionData)) {
			// Approval status is determined before block is processed, like when synchronizing
			Transaction.fromData(repository, blockTransactionData).setInitialApprovalStatus();
			assertTrue(block.addTransaction(blockTransactionData));
		}
		block.sign();
		return block;
	}

}
