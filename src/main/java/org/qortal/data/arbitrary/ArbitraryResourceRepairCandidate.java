package org.qortal.data.arbitrary;

/**
 * One row of a metadata repair page: a resource, plus the two facts the repair pass needs about it.
 * <p>
 * This exists as a separate type rather than as extra fields on {@link ArbitraryResourceData}
 * because that class is serialised straight to the API - it is the response entity of
 * {@code /arbitrary/resources/search}. Adding query-only bookkeeping to it put internal state on
 * the wire, and the usual workaround (hide the fields from the JSON mapper) is fragile here: the
 * API's provider is whichever JAXB/JSON mapper Jersey resolves at runtime, so it takes more than
 * one annotation to keep a public field out of a response. Keeping the state in its own type means
 * nothing has to be suppressed, and no future mapper can start leaking it again.
 * <p>
 * This class is never serialised, so it carries no mapping annotations of its own.
 */
public class ArbitraryResourceRepairCandidate {

	/** The resource this row describes. */
	public final ArbitraryResourceData resource;

	/**
	 * Metadata hash advertised by the resource's latest transaction, or {@code null} if that
	 * transaction carries none.
	 * <p>
	 * Carried out of the repair query so the caller can locate the metadata file on disk without a
	 * second lookup per row. At backlog scale that distinction matters: one extra round-trip per
	 * resource turns a batch of a thousand rows into a thousand sequential queries.
	 */
	public final byte[] latestMetadataHash;

	/**
	 * Whether the resource needs a metadata row rewritten - either it has no row at all, or it has
	 * one that the read path would discard because it holds no content.
	 * <p>
	 * The query returns a whole page rather than only its repairable rows, because the caller needs
	 * an unfiltered page to advance its keyset cursor. This flag is what lets it select the
	 * repairable subset from that page.
	 */
	public final boolean needsRepair;

	public ArbitraryResourceRepairCandidate(ArbitraryResourceData resource, byte[] latestMetadataHash, boolean needsRepair) {
		this.resource = resource;
		this.latestMetadataHash = latestMetadataHash;
		this.needsRepair = needsRepair;
	}
}
