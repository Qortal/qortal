package org.qortal.data.transaction;

import io.swagger.v3.oas.annotations.media.Schema;
import org.qortal.transaction.Transaction.TransactionType;

import javax.xml.bind.Unmarshaller;
import javax.xml.bind.annotation.XmlAccessType;
import javax.xml.bind.annotation.XmlAccessorType;
import javax.xml.bind.annotation.XmlTransient;
import java.util.Collections;
import java.util.List;

// All properties to be converted to JSON via JAXB
@XmlAccessorType(XmlAccessType.FIELD)
@Schema(allOf = { TransactionData.class })
public class CancelAllGroupInvitesTransactionData extends TransactionData {

	// Properties
	@Schema(description = "admin's public key", example = "2tiMr5LTpaWCgbRvkPK8TFd7k63DyHJMMFFsz9uBf1ZP")
	private byte[] adminPublicKey;
	@Schema(description = "group ID")
	private int groupId;
	/** References to GROUP_INVITE transactions, used to rebuild invites during orphaning. */
	// No need to ever expose this via API
	@XmlTransient
	@Schema(hidden = true)
	private List<byte[]> inviteReferences = Collections.emptyList();

	// Constructors

	// For JAXB
	protected CancelAllGroupInvitesTransactionData() {
		super(TransactionType.CANCEL_ALL_GROUP_INVITES);
	}

	public void afterUnmarshal(Unmarshaller u, Object parent) {
		this.creatorPublicKey = this.adminPublicKey;
	}

	/** From repository */
	public CancelAllGroupInvitesTransactionData(BaseTransactionData baseTransactionData, int groupId, List<byte[]> inviteReferences) {
		super(TransactionType.CANCEL_ALL_GROUP_INVITES, baseTransactionData);

		this.adminPublicKey = baseTransactionData.creatorPublicKey;
		this.groupId = groupId;
		this.inviteReferences = inviteReferences;
	}

	/** From network/API */
	public CancelAllGroupInvitesTransactionData(BaseTransactionData baseTransactionData, int groupId) {
		this(baseTransactionData, groupId, Collections.emptyList());
	}

	// Getters / setters

	public byte[] getAdminPublicKey() {
		return this.adminPublicKey;
	}

	public int getGroupId() {
		return this.groupId;
	}

	public List<byte[]> getInviteReferences() {
		return this.inviteReferences;
	}

	public void setInviteReferences(List<byte[]> inviteReferences) {
		this.inviteReferences = inviteReferences;
	}

}
