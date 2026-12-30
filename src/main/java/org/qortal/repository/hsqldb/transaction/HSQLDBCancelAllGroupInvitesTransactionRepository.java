package org.qortal.repository.hsqldb.transaction;

import org.qortal.data.transaction.BaseTransactionData;
import org.qortal.data.transaction.CancelAllGroupInvitesTransactionData;
import org.qortal.data.transaction.TransactionData;
import org.qortal.repository.DataException;
import org.qortal.repository.hsqldb.HSQLDBRepository;
import org.qortal.repository.hsqldb.HSQLDBSaver;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public class HSQLDBCancelAllGroupInvitesTransactionRepository extends HSQLDBTransactionRepository {

	public HSQLDBCancelAllGroupInvitesTransactionRepository(HSQLDBRepository repository) {
		this.repository = repository;
	}

	TransactionData fromBase(BaseTransactionData baseTransactionData) throws DataException {
		String sql = "SELECT group_id FROM CancelAllGroupInvitesTransactions WHERE signature = ?";

		try (ResultSet resultSet = this.repository.checkedExecute(sql, baseTransactionData.getSignature())) {
			if (resultSet == null)
				return null;

			int groupId = resultSet.getInt(1);

			return new CancelAllGroupInvitesTransactionData(baseTransactionData, groupId, this.getInviteReferences(baseTransactionData.getSignature()));
		} catch (SQLException e) {
			throw new DataException("Unable to fetch cancel all group invites transaction from repository", e);
		}
	}

	private List<byte[]> getInviteReferences(byte[] signature) throws DataException {
		String sql = "SELECT invite_reference FROM CancelledGroupInvites WHERE signature = ?";

		List<byte[]> inviteReferences = new ArrayList<>();

		try (ResultSet resultSet = this.repository.checkedExecute(sql, signature)) {
			if (resultSet == null)
				return inviteReferences;

			do {
				inviteReferences.add(resultSet.getBytes(1));
			} while (resultSet.next());

			return inviteReferences;
		} catch (SQLException e) {
			throw new DataException("Unable to fetch cancelled group invites from repository", e);
		}
	}

	@Override
	public void save(TransactionData transactionData) throws DataException {
		CancelAllGroupInvitesTransactionData cancelAllGroupInvitesTransactionData = (CancelAllGroupInvitesTransactionData) transactionData;

		HSQLDBSaver saveHelper = new HSQLDBSaver("CancelAllGroupInvitesTransactions");

		saveHelper.bind("signature", cancelAllGroupInvitesTransactionData.getSignature()).bind("admin", cancelAllGroupInvitesTransactionData.getAdminPublicKey())
				.bind("group_id", cancelAllGroupInvitesTransactionData.getGroupId());

		try {
			saveHelper.execute(this.repository);

			// Replace any previous references, as there are none again after orphaning
			this.repository.delete("CancelledGroupInvites", "signature = ?", cancelAllGroupInvitesTransactionData.getSignature());

			for (byte[] inviteReference : cancelAllGroupInvitesTransactionData.getInviteReferences()) {
				HSQLDBSaver inviteSaveHelper = new HSQLDBSaver("CancelledGroupInvites");

				inviteSaveHelper.bind("signature", cancelAllGroupInvitesTransactionData.getSignature()).bind("invite_reference", inviteReference);

				inviteSaveHelper.execute(this.repository);
			}
		} catch (SQLException e) {
			throw new DataException("Unable to save cancel all group invites transaction into repository", e);
		}
	}

}
