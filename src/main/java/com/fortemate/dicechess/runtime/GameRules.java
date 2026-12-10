package com.fortemate.dicechess.runtime;

/**
 * Resolved rules and starting position fixed when a configured game is created.
 *
 * @param presetId the server's ruleset identifier
 * @param profile the rule profile identifier
 * @param layout the starting board layout identifier
 * @param rollPolicy the dice policy identifier
 * @param revision the ruleset revision
 * @param initialDfen the game's initial position
 * @param scharnaglNumber the Chess960 starting-position number, or {@code null} if absent
 */
public record GameRules(
		String presetId,
		String profile,
		String layout,
		String rollPolicy,
		int revision,
		String initialDfen,
		Integer scharnaglNumber) {}
