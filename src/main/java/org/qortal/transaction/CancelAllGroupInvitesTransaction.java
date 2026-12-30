package org.qortal.transaction;

import org.qortal.account.Account;
import org.qortal.asset.Asset;
import org.qortal.block.BlockChain;
import org.qortal.data.group.GroupData;
import org.qortal.data.transaction.CancelAllGroupInvitesTransactionData;
import org.qortal.data.transaction.TransactionData;
import org.qortal.group.Group;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;

import java.util.Collections;
import java.util.List;

public class CancelAllGroupInvitesTransaction extends Transaction {

	// Properties

	private CancelAllGroupInvitesTransactionData cancelAllGroupInvitesTransactionData;

	// Constructors

	public CancelAllGroupInvitesTransaction(Repository repository, TransactionData transactionData) {
		super(repository, transactionData);

		this.cancelAllGroupInvitesTransactionData = (CancelAllGroupInvitesTransactionData) this.transactionData;
	}

	// More information

	@Override
	public List<String> getRecipientAddresses() throws DataException {
		return Collections.emptyList();
	}

	// Navigation

	public Account getAdmin() {
		return this.getCreator();
	}

	// Group approval

	@Override
	public boolean needsGroupApproval() throws DataException {
		// With a group ID this always needs approval, also when sent by an admin of that group
		return this.cancelAllGroupInvitesTransactionData.getTxGroupId() != Group.NO_GROUP;
	}

	// Processing

	@Override
	public ValidationResult isValid() throws DataException {
		if (this.cancelAllGroupInvitesTransactionData.getTimestamp() < BlockChain.getInstance().getCancelAllGroupInvitesTimestamp())
			return ValidationResult.NOT_YET_RELEASED;

		int groupId = this.cancelAllGroupInvitesTransactionData.getGroupId();

		// Check group exists
		if (!this.repository.getGroupRepository().groupExists(groupId))
			return ValidationResult.GROUP_DOES_NOT_EXIST;

		ValidationResult adminResult = this.isAllowedByGroup();
		if (adminResult != ValidationResult.OK)
			return adminResult;

		// Check there's something to cancel
		if (this.repository.getGroupRepository().getInvitesByGroupId(groupId, 1, null, null).isEmpty())
			return ValidationResult.INVITE_UNKNOWN;

		// Check creator has enough funds
		if (getAdmin().getConfirmedBalance(Asset.QORT) < this.cancelAllGroupInvitesTransactionData.getFee())
			return ValidationResult.NO_BALANCE;

		return ValidationResult.OK;
	}

	@Override
	public ValidationResult isProcessable() throws DataException {
		// Group might have changed while waiting for approval
		return this.isAllowedByGroup();
	}

	private ValidationResult isAllowedByGroup() throws DataException {
		GroupData groupData = this.repository.getGroupRepository().fromGroupId(this.cancelAllGroupInvitesTransactionData.getGroupId());

		// Check admin is actually an admin
		if (!this.repository.getGroupRepository().adminExists(groupData.getGroupId(), getAdmin().getAddress()))
			return ValidationResult.NOT_GROUP_ADMIN;

		// Groups owned by the null account decide by their own approval. In other groups any admin can decide alone, so no group is asked.
		int requiredTxGroupId = Group.NULL_OWNER_ADDRESS.equals(groupData.getOwner()) ? groupData.getGroupId() : Group.NO_GROUP;
		if (this.cancelAllGroupInvitesTransactionData.getTxGroupId() != requiredTxGroupId)
			return ValidationResult.GROUP_APPROVAL_REQUIRED;

		return ValidationResult.OK;
	}

	@Override
	public void preProcess() throws DataException {
		// Nothing to do
	}

	@Override
	public void process() throws DataException {
		// Update group's invites
		Group group = new Group(this.repository, this.cancelAllGroupInvitesTransactionData.getGroupId());
		group.cancelAllInvites(this.cancelAllGroupInvitesTransactionData);

		// Save this transaction with references to invite transactions that can help restore state
		this.repository.getTransactionRepository().save(this.cancelAllGroupInvitesTransactionData);
	}

	@Override
	public void orphan() throws DataException {
		// Revert group's invites
		Group group = new Group(this.repository, this.cancelAllGroupInvitesTransactionData.getGroupId());
		group.uncancelAllInvites(this.cancelAllGroupInvitesTransactionData);

		// Save this transaction with removed references
		this.repository.getTransactionRepository().save(this.cancelAllGroupInvitesTransactionData);
	}

}
