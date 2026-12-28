package org.qortal.crosschain;

import java.util.Map;

import static java.util.Arrays.stream;
import static java.util.stream.Collectors.toMap;

public enum AcctMode {
	OFFERING(0), TRADING(1), CANCELLED(2), REFUNDED(3), REDEEMED(4),
	// WebSocket withdrawal only. Never decode this value from an AT.
	UNAVAILABLE(-1);

	public final int value;
	private static final Map<Integer, AcctMode> map = stream(AcctMode.values())
			.filter(mode -> mode != UNAVAILABLE).collect(toMap(mode -> mode.value, mode -> mode));

	AcctMode(int value) {
		this.value = value;
	}

	public static AcctMode valueOf(int value) {
		return map.get(value);
	}
}
