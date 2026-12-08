package org.qortal.repository;

import org.qortal.api.SearchMode;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryTransactionDataHashWrapper;
import org.qortal.data.arbitrary.ArbitraryResourceCursor;
import org.qortal.data.arbitrary.ArbitraryResourceData;
import org.qortal.data.arbitrary.ArbitraryResourceMetadata;
import org.qortal.data.arbitrary.ArbitraryResourceRepairCandidate;
import org.qortal.data.arbitrary.ArbitraryResourceStatus;
import org.qortal.data.transaction.ArbitraryTransactionData;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;

import java.util.List;

public interface ArbitraryRepository {

	// Utils

	public boolean isDataLocal(byte[] signature) throws DataException;

	public byte[] fetchData(byte[] signature) throws DataException;


	// Transaction related

	public void save(ArbitraryTransactionData arbitraryTransactionData) throws DataException;

	public void delete(ArbitraryTransactionData arbitraryTransactionData) throws DataException;

	public List<ArbitraryTransactionData> getArbitraryTransactions(String name, Service service, String identifier, long since) throws DataException;

	List<ArbitraryTransactionData> getLatestArbitraryTransactions() throws DataException;

	List<ArbitraryTransactionData> getLatestArbitraryTransactions(Integer limit) throws DataException;

	/** Lightweight fetch — returns only (signature, service, name, identifier) ordered newest-first. */
	List<ArbitraryTransactionDataHashWrapper> getArbitraryTransactionSignaturesLite() throws DataException;

	List<ArbitraryTransactionData> getLatestArbitraryTransactionsByName(String name) throws DataException;

	public ArbitraryTransactionData getSingleTransactionBySignature(byte[] signature) throws DataException;

	public ArbitraryTransactionData getInitialTransaction(String name, Service service, Method method, String identifier) throws DataException;

	public ArbitraryTransactionData getLatestTransaction(String name, Service service, Method method, String identifier) throws DataException;

	public List<ArbitraryTransactionData> getArbitraryTransactions(boolean requireName, Integer limit, Integer offset, Boolean reverse) throws DataException;


	// Resource related

	public ArbitraryResourceData getArbitraryResource(Service service, String name, String identifier) throws DataException;

	public byte[] getLatestSignature(Service service, String name, String identifier) throws DataException;

	public byte[] getMetadataHashBySignature(byte[] signature) throws DataException;

	/**
	 * One page of resources, each flagged with whether it has a row in {@code ArbitraryMetadataCache}.
	 * <p>
	 * This is the keyed counterpart to {@code getArbitraryTransactionSignaturesLite()}: rather than
	 * walking every arbitrary transaction from newest to oldest and testing each one, the database
	 * resolves the gap directly with an anti-join. That matters in practice because the number of
	 * missing rows can be large (tens of thousands on a restored data directory) and a sequential
	 * walk only repairs the newest few thousand before the next scheduled pass restarts it.
	 * <p>
	 * <b>Paging contract.</b> The page is selected from the resource table <em>first</em>, and only
	 * that page is tested against the metadata table. Because the page is built before the test, the
	 * returned list contains the whole page - not just its repairable rows - with each entry's
	 * {@link ArbitraryResourceRepairCandidate#needsRepair} flag saying which is which. A caller
	 * wanting only candidates filters on that flag; a caller driving a cursor uses the last element.
	 * <p>
	 * Returning the page unfiltered is deliberate. If the query filtered, then a page containing
	 * nothing repairable would come back empty, which is indistinguishable from the end of the
	 * table - and on a real node most pages <em>are</em> already correct, so a filtered sweep would
	 * stop almost immediately.
	 * <p>
	 * Not every candidate can necessarily be repaired locally - the caller may be missing the
	 * metadata file for some of them. So that a caller can sweep the whole backlog in bounded
	 * batches without re-reading rows it has already considered, it passes the position of the last
	 * row of the previous page as {@code before} on the next call. That is keyset pagination, so it
	 * stays cheap no matter how deep into the backlog the caller walks.
	 * <p>
	 * The cursor is the full primary key {@code (created, name, identifier)}, not {@code created}
	 * alone. {@code created_when} is a block timestamp, so a busy block publishes many resources
	 * with an identical value; a single-column bound either skips every row tied at a page boundary
	 * or, with {@code <=}, re-reads a whole tie group forever once it exceeds a page.
	 *
	 * @param limit maximum number of resource rows to examine (the page size), or {@code null} for
	 *              no limit
	 * @param before the position of the last row already walked, or {@code null} to start from the
	 *               newest resource. Pass the last entry of the previous page.
	 * @return the whole page, newest first, each entry flagged via
	 *         {@link ArbitraryResourceRepairCandidate#needsRepair}
	 */
	List<ArbitraryResourceRepairCandidate> getResourcesMissingMetadataCacheRow(Integer limit, ArbitraryResourceCursor before) throws DataException;

	/**
	 * Whether a row exists in {@code ArbitraryMetadataCache} for the given resource.
	 * <p>
	 * This is the authoritative "do we already have metadata for this resource" test, because the
	 * resource search API joins this table. A metadata file existing on disk is not sufficient: a
	 * resource can have the file locally and still have no cached metadata, in which case search
	 * results omit the {@code metadata} object entirely.
	 *
	 * @param service the resource service
	 * @param name the resource name (as stored, not lower-cased)
	 * @param identifier the resource identifier, or {@code null} for the default resource
	 * @return true if a metadata cache row exists for this resource
	 */
	public boolean hasArbitraryMetadata(Service service, String name, String identifier) throws DataException;

	/**
	 * Writes {@code ArbitraryMetadataCache} rows in a single batch, committing once.
	 * <p>
	 * This exists because the normal write path is far too slow to clear a backlog. Each repair
	 * through {@code updateArbitraryResourceCacheIncludingMetadata} rewrites the resource row and
	 * the status as well, and commits twice - roughly 68ms per commit on an embedded HSQLDB, so
	 * about a thousand minutes' worth of work for a backlog of tens of thousands. The repair sweep
	 * only gets a few minutes every five, so a queue-based sweep can never catch up.
	 * <p>
	 * A missing metadata row is a purely local, deterministic defect: the latest transaction already
	 * carries the hash, and the metadata file is already on disk. Nothing has to be fetched, so
	 * nothing has to be queued. Repairing it is a single upsert into the metadata table - the
	 * resource row and its status are already correct - so a whole batch can be written and
	 * committed in one go.
	 * <p>
	 * Rows with no title are ignored, matching the resource search API, which only surfaces a
	 * {@code metadata} object when it has content.
	 *
	 * @param metadataRows rows to upsert; {@code null} or empty is a no-op
	 * @return the number of rows written
	 */
	int saveArbitraryMetadataBatch(List<ArbitraryResourceMetadata> metadataRows) throws DataException;

	public List<ArbitraryResourceData> getArbitraryResources(Integer limit, Integer offset, Boolean reverse) throws DataException;

	public List<ArbitraryResourceData> getArbitraryResources(Service service, String identifier, List<String> names, boolean defaultResource, Boolean followedOnly, Boolean excludeBlocked, Boolean includeMetadata, Boolean includeStatus, Integer limit, Integer offset, Boolean reverse) throws DataException;

	public List<ArbitraryResourceData> searchArbitraryResources(Service service, String query, String identifier, List<String> names, String title, String description, List<String> keywords, boolean prefixOnly, List<String> namesFilter, boolean defaultResource, SearchMode mode, Integer minLevel, Boolean followedOnly, Boolean excludeBlocked, Boolean includeMetadata, Boolean includeStatus, Long before, Long after, Integer limit, Integer offset, Boolean reverse) throws DataException;

	List<ArbitraryResourceData> searchArbitraryResourcesSimple(
			Service service,
			String identifier,
			List<String> names,
			boolean prefixOnly,
			Long before,
			Long after,
			Integer limit,
			Integer offset,
			Boolean reverse,
			Boolean caseInsensitive) throws DataException;

	// Arbitrary resources cache save/load

	public void save(ArbitraryResourceData arbitraryResourceData) throws DataException;
	public void setStatus(ArbitraryResourceData arbitraryResourceData, ArbitraryResourceStatus.Status status) throws DataException;
	public void delete(ArbitraryResourceData arbitraryResourceData) throws DataException;

	public void save(ArbitraryResourceMetadata metadata) throws DataException;
	public void delete(ArbitraryResourceMetadata metadata) throws DataException;
}
