package org.qortal.data.arbitrary;

import javax.xml.bind.annotation.XmlAccessType;
import javax.xml.bind.annotation.XmlAccessorType;

/**
 * Snapshot of the background metadata cache repair sweep.
 * <p>
 * The sweep can legitimately run for many minutes on a large backlog, and until now the only way
 * to tell "is it working?" from "is it stuck?" was to read the log. That made restarting the node
 * out of doubt the easiest option, which throws the persisted cursor away and re-walks the newest
 * rows - the slowest end of the table and the least likely to need repair. This snapshot exists so
 * an operator can answer the question with one request instead.
 * <p>
 * All fields describe a single moment and are not internally consistent across a cycle boundary;
 * treat them as a dashboard, not a transaction.
 */
@XmlAccessorType(XmlAccessType.FIELD)
public class ArbitraryResourceRepairProgress {

	/** Whether the repair thread is currently inside a sweep cycle. */
	private boolean running;

	/** Persisted keyset cursor, or null when the sweep reached the end of the backlog. */
	private String cursor;

	/** Resources examined in the most recently completed cycle. */
	private int lastCycleExamined;

	/** Metadata rows written in the most recently completed cycle. */
	private int lastCycleRepaired;

	/** Resources examined since this node started. */
	private long totalExamined;

	/** Metadata rows written since this node started. */
	private long totalRepaired;

	/** Wall-clock time the most recent cycle finished, in milliseconds, or 0 if none has. */
	private long lastCycleCompleted;

	/** Wall-clock time the sweep last wrote at least one row, in milliseconds, or 0 if never. */
	private long lastRepairTime;

	public ArbitraryResourceRepairProgress() {
	}

	public ArbitraryResourceRepairProgress(boolean running, String cursor, int lastCycleExamined,
			int lastCycleRepaired, long totalExamined, long totalRepaired, long lastCycleCompleted,
			long lastRepairTime) {
		this.running = running;
		this.cursor = cursor;
		this.lastCycleExamined = lastCycleExamined;
		this.lastCycleRepaired = lastCycleRepaired;
		this.totalExamined = totalExamined;
		this.totalRepaired = totalRepaired;
		this.lastCycleCompleted = lastCycleCompleted;
		this.lastRepairTime = lastRepairTime;
	}

	public boolean isRunning() {
		return this.running;
	}

	public String getCursor() {
		return this.cursor;
	}

	public int getLastCycleExamined() {
		return this.lastCycleExamined;
	}

	public int getLastCycleRepaired() {
		return this.lastCycleRepaired;
	}

	public long getTotalExamined() {
		return this.totalExamined;
	}

	public long getTotalRepaired() {
		return this.totalRepaired;
	}

	public long getLastCycleCompleted() {
		return this.lastCycleCompleted;
	}

	public long getLastRepairTime() {
		return this.lastRepairTime;
	}

	/**
	 * The gap between what the sweep has looked at and what it has fixed.
	 * <p>
	 * A non-zero value is normal: a candidate can only be repaired when its metadata file is
	 * already on disk, so a backlog of not-yet-fetched files shows up here. What matters is
	 * whether this number is falling across cycles. If it is not, the sweep is walking faster than
	 * it can repair and the missing files - not the sweep - are the problem.
	 */
	public long getUnrepairedBacklog() {
		return this.totalExamined - this.totalRepaired;
	}
}
