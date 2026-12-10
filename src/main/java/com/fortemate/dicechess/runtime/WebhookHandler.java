package com.fortemate.dicechess.runtime;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Authenticates and dispatches DiceChess webhook deliveries to a {@link BotStrategy}.
 *
 * <p>The unsigned legacy version-1 ownership handshake is preserved. Version-2 verification
 * challenges are authenticated against the pending key and return a cryptographic activation
 * response proof. Game decisions are authenticated over the exact raw body under active and/or
 * pending keys before any decision-specific state is read. A strategy runtime exception is
 * converted to a bounded error response and its message is never returned to the caller.
 *
 * <p>Remote legal-moves fetching is disabled by default. Call {@link #withLegalMovesFetch()} to enable it.
 */
public final class WebhookHandler {

	/** Header carrying the delivery's Unix-epoch-seconds timestamp. */
	public static final String TIMESTAMP_HEADER = "x-dicechess-timestamp";

	/** Header carrying the hex HMAC-SHA256 signature (see {@link Signatures}). */
	public static final String SIGNATURE_HEADER = "x-dicechess-signature";

	/** The default play-api base URL used when none is explicitly provided. */
	public static final String DEFAULT_PLAY_API_BASE_URL = "https://api.fortemate.com";

	private static final String FIELD_CLOCKS = "clocks";
	private static final String FIELD_LEGAL_MOVES = "legalMoves";
	private static final String FIELD_TIME_CONTROL = "timeControl";
	private static final String FIELD_CUBE_OWNER = "cubeOwner";
	private static final String FIELD_NONCE = "nonce";
	private static final String FIELD_VERSION = "version";
	private static final String ERROR_MALFORMED_ENVELOPE = "malformed envelope";
	private static final String ERROR_STRATEGY_FAILED = "strategy failed";
	private static final String ERROR_STRATEGY_NO_ACTION = "strategy returned no action";
	private static final String SEAT_BLACK = "Black";
	private static final String SEAT_WHITE = "White";
	private static final String VARIANT_FISCHER = "Fischer";

	private static final String MEMBER_RESIGN = "resign";
	private static final String RESIGN_POLICY_REQUIRED = "resignPolicy must not be null";
	private static final String MEMBER_DECISION_ID = "decisionId";
	private static final String MEMBER_OFFER_DOUBLE = "offerDouble";
	private static final String MEMBER_ACCEPT_DOUBLE = "acceptDouble";

	private static final Gson GSON = new Gson();
	private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
	private static final Duration FALLBACK_TIMEOUT = Duration.ofSeconds(5);

	private final WebhookKeys keys;
	private final String playApiBaseUrl;
	private final BotStrategy strategy;
	private final ResignPolicy resignPolicy;
	private final boolean legalMovesFetchEnabled;

	/**
	 * Creates a handler with a single active secret and the default Play API base URL for optional legal-moves fetching.
	 *
	 * @param secret the webhook secret issued by the platform
	 * @param strategy the decision-oriented bot strategy
	 */
	public WebhookHandler(String secret, BotStrategy strategy) {
		this(secret, DEFAULT_PLAY_API_BASE_URL, strategy, ResignPolicy.NEVER);
	}

	/**
	 * Creates a handler with a single active secret and an explicit Play API base URL for optional legal-moves fetching.
	 *
	 * @param secret the webhook secret issued by the platform
	 * @param playApiBaseUrl play-api's base URL (defaults to {@value #DEFAULT_PLAY_API_BASE_URL} if null);
	 *     a trailing slash is tolerated
	 * @param strategy the decision-oriented bot strategy
	 */
	public WebhookHandler(String secret, String playApiBaseUrl, BotStrategy strategy) {
		this(secret, playApiBaseUrl, strategy, ResignPolicy.NEVER);
	}

	/**
	 * Creates a handler with a single active secret, play-api base URL, and custom resign policy.
	 *
	 * @param secret the webhook secret issued by the platform
	 * @param playApiBaseUrl play-api's base URL (defaults to {@value #DEFAULT_PLAY_API_BASE_URL} if null);
	 *     a trailing slash is tolerated
	 * @param strategy the decision-oriented bot strategy
	 * @param resignPolicy the policy consulted before strategy dispatch
	 */
	public WebhookHandler(String secret, String playApiBaseUrl, BotStrategy strategy, ResignPolicy resignPolicy) {
		var requiredSecret = Objects.requireNonNull(secret, "secret must not be null");
		if (requiredSecret.isBlank()) {
			throw new IllegalArgumentException("secret must not be blank");
		}
		this.keys = WebhookKeys.activeOnly(requiredSecret);
		this.playApiBaseUrl = normalizeBaseUrl(playApiBaseUrl);
		this.strategy = Objects.requireNonNull(strategy, "strategy must not be null");
		this.resignPolicy = Objects.requireNonNull(resignPolicy, RESIGN_POLICY_REQUIRED);
		this.legalMovesFetchEnabled = false;
	}

	/**
	 * Creates a handler with immutable keys and the default Play API base URL for optional legal-moves fetching.
	 *
	 * @param keys the active and/or pending webhook keys
	 * @param strategy the decision-oriented bot strategy
	 */
	public WebhookHandler(WebhookKeys keys, BotStrategy strategy) {
		this(keys, DEFAULT_PLAY_API_BASE_URL, strategy, ResignPolicy.NEVER);
	}

	/**
	 * Creates a handler with immutable keys and an explicit Play API base URL for optional legal-moves fetching.
	 *
	 * @param keys the active and/or pending webhook keys
	 * @param playApiBaseUrl play-api's base URL (defaults to {@value #DEFAULT_PLAY_API_BASE_URL} if null);
	 *     a trailing slash is tolerated
	 * @param strategy the decision-oriented bot strategy
	 */
	public WebhookHandler(WebhookKeys keys, String playApiBaseUrl, BotStrategy strategy) {
		this(keys, playApiBaseUrl, strategy, ResignPolicy.NEVER);
	}

	/**
	 * Creates a handler with an immutable key configuration, play-api base URL, and custom resign policy.
	 *
	 * @param keys the active and/or pending webhook keys
	 * @param playApiBaseUrl play-api's base URL (defaults to {@value #DEFAULT_PLAY_API_BASE_URL} if null);
	 *     a trailing slash is tolerated
	 * @param strategy the decision-oriented bot strategy
	 * @param resignPolicy the policy consulted before strategy dispatch
	 */
	public WebhookHandler(
			WebhookKeys keys, String playApiBaseUrl, BotStrategy strategy, ResignPolicy resignPolicy) {
		this.keys = Objects.requireNonNull(keys, "keys must not be null");
		this.playApiBaseUrl = normalizeBaseUrl(playApiBaseUrl);
		this.strategy = Objects.requireNonNull(strategy, "strategy must not be null");
		this.resignPolicy = Objects.requireNonNull(resignPolicy, RESIGN_POLICY_REQUIRED);
		this.legalMovesFetchEnabled = false;
	}

	/**
	 * Creates a handler identical to {@code source} except for its resign policy.
	 *
	 * <p>Used to derive a draining handler from a running one without rebuilding, or losing, the keys, the play-api
	 * base URL, strategy, or legal-moves fetch setting the application configured.
	 *
	 * @param source the handler to copy
	 * @param resignPolicy the policy the copy consults before strategy dispatch
	 */
	public WebhookHandler(WebhookHandler source, ResignPolicy resignPolicy) {
		this(source, resignPolicy, Objects.requireNonNull(source, "source must not be null").legalMovesFetchEnabled);
	}

	private WebhookHandler(WebhookHandler source, ResignPolicy resignPolicy, boolean legalMovesFetchEnabled) {
		this.keys = source.keys;
		this.playApiBaseUrl = source.playApiBaseUrl;
		this.strategy = source.strategy;
		this.resignPolicy = Objects.requireNonNull(resignPolicy, RESIGN_POLICY_REQUIRED);
		this.legalMovesFetchEnabled = legalMovesFetchEnabled;
	}

	/**
	 * Creates a copy that fetches the move tree from {@code GET /games/{id}/moves} when a pending turn's
	 * inline tree is missing or {@code null}. Supplied inline trees take precedence.
	 *
	 * @return a handler with the remote legal-moves fallback enabled
	 */
	public WebhookHandler withLegalMovesFetch() {
		return new WebhookHandler(this, resignPolicy, true);
	}

	/**
	 * Creates a copy with the default behavior, using only inline trees. When no tree is supplied,
	 * the strategy receives {@code null}.
	 *
	 * @return a handler with the remote legal-moves fallback disabled
	 */
	public WebhookHandler withoutLegalMovesFetch() {
		return new WebhookHandler(this, resignPolicy, false);
	}

	/**
	 * Returns the immutable key configuration used by this handler.
	 *
	 * @return the webhook keys
	 */
	public WebhookKeys keys() {
		return keys;
	}

	/**
	 * Returns the resign policy used by this handler.
	 *
	 * @return the resign policy
	 */
	public ResignPolicy resignPolicy() {
		return resignPolicy;
	}

	/**
	 * Handles one webhook request.
	 *
	 * @param headers the request headers; lookup is case-insensitive
	 * @param rawBody the request body exactly as received
	 * @param nowEpochSeconds the verifier's current Unix epoch time in seconds
	 * @return status 200 for a successful handshake/decision, 400 for a malformed or unknown
	 *     envelope, 401 for a missing/expired/wrong signature, or 500 for a strategy failure
	 */
	public Response handle(Map<String, String> headers, String rawBody, long nowEpochSeconds) {
		String type;
		try {
			type = readEnvelopeType(rawBody);
		} catch (RuntimeException _) {
			return error(400, "malformed JSON body");
		}

		if (type.equals("verification")) {
			try {
				var envelope = parseEnvelope(rawBody);
				if (!requiredString(envelope, "type").equals(type)) {
					return error(400, ERROR_MALFORMED_ENVELOPE);
				}
				return handleVerification(headers, rawBody, envelope, nowEpochSeconds);
			} catch (RuntimeException _) {
				return error(400, ERROR_MALFORMED_ENVELOPE);
			}
		}
		if (!type.equals("yourTurn")
				&& !type.equals("drawDecision")
				&& !type.equals("doubleOpportunity")
				&& !type.equals("doubleDecision")) {
			return error(400, "unrecognized delivery type");
		}

		Response authenticationFailure;
		try {
			authenticationFailure = authenticate(headers, rawBody, nowEpochSeconds);
		} catch (RuntimeException _) {
			return error(401, "malformed signature headers");
		}
		if (authenticationFailure != null) {
			return authenticationFailure;
		}

		try {
			var envelope = parseEnvelope(rawBody);
			if (!requiredString(envelope, "type").equals(type)) {
				return error(400, ERROR_MALFORMED_ENVELOPE);
			}
			return switch (type) {
				case "yourTurn" -> yourTurn(envelope);
				case "drawDecision" -> drawDecision(envelope);
				case "doubleOpportunity" -> doubleOpportunity(envelope);
				case "doubleDecision" -> doubleDecision(envelope);
				default -> error(400, "unrecognized delivery type");
			};
		} catch (RuntimeException _) {
			return error(400, ERROR_MALFORMED_ENVELOPE);
		}
	}

	/**
	 * Reads only play-api's canonical first-field discriminator, leaving full state parsing until
	 * after authentication.
	 */
	private static String readEnvelopeType(String rawBody) {
		try (var reader = new JsonReader(new StringReader(rawBody))) {
			if (reader.peek() != JsonToken.BEGIN_OBJECT) {
				throw new IllegalArgumentException("envelope must be an object");
			}
			reader.beginObject();
			if (!reader.hasNext() || !reader.nextName().equals("type")) {
				throw new IllegalArgumentException("type must be the first envelope field");
			}
			if (reader.peek() != JsonToken.STRING) {
				throw new IllegalArgumentException("type must be a string");
			}
			var type = reader.nextString();
			if (type.isBlank()) {
				throw new IllegalArgumentException("type must not be blank");
			}
			return type;
		} catch (IOException e) {
			throw new IllegalArgumentException("malformed JSON body", e);
		}
	}

	private static JsonObject parseEnvelope(String rawBody) {
		var envelope = GSON.fromJson(rawBody, JsonObject.class);
		if (envelope == null) {
			throw new IllegalArgumentException("envelope must be an object");
		}
		return envelope;
	}

	private Response handleVerification(
			Map<String, String> headers, String rawBody, JsonObject envelope, long now) {
		if (!envelope.has(FIELD_VERSION) || envelope.get(FIELD_VERSION).isJsonNull()) {
			return legacyHandshake(envelope);
		}
		var versionElement = envelope.get(FIELD_VERSION);
		if (!versionElement.isJsonPrimitive() || !versionElement.getAsJsonPrimitive().isNumber()) {
			return error(400, "malformed version");
		}
		long version;
		try {
			version = exactLong(versionElement);
		} catch (ArithmeticException | IllegalArgumentException _) {
			return error(400, "malformed version");
		}

		if (version == 1) {
			return legacyHandshake(envelope);
		}
		if (version == 2) {
			return verificationV2(headers, rawBody, envelope, now);
		}
		return error(400, "unsupported version");
	}

	private static Response legacyHandshake(JsonObject envelope) {
		var nonce = envelope.has(FIELD_NONCE) && !envelope.get(FIELD_NONCE).isJsonNull()
				? envelope.get(FIELD_NONCE).getAsString()
				: "";
		var body = new JsonObject();
		body.addProperty(FIELD_NONCE, nonce);
		return new Response(200, GSON.toJson(body));
	}

	private Response verificationV2(
			Map<String, String> headers, String rawBody, JsonObject envelope, long now) {
		if (!keys.hasPending()) {
			return error(401, "missing pending key");
		}
		var lowercased = lowercaseKeys(headers);
		var timestampHeader = lowercased.get(TIMESTAMP_HEADER);
		var signatureHeader = lowercased.get(SIGNATURE_HEADER);
		if (timestampHeader == null || signatureHeader == null) {
			return error(401, "missing signature headers");
		}

		long timestamp;
		try {
			timestamp = Long.parseLong(timestampHeader);
		} catch (NumberFormatException _) {
			return error(401, "malformed timestamp header");
		}

		if (!Signatures.verify(keys.pending(), timestamp, rawBody, signatureHeader, now)) {
			return error(401, "invalid or expired signature");
		}

		var bot = requiredObject(envelope, "bot");
		requiredString(bot, "team");
		requiredString(bot, "name");
		requiredString(envelope, "setupId");
		requiredString(envelope, "revision");
		var nonce = requiredString(envelope, FIELD_NONCE);
		validateVerificationV2Nonce(nonce);

		var proof = Signatures.activationProof(keys.pending(), rawBody);
		var body = new JsonObject();
		body.addProperty(FIELD_NONCE, nonce);
		body.addProperty("proof", proof);
		return new Response(200, GSON.toJson(body));
	}

	private static void validateVerificationV2Nonce(String nonce) {
		if (nonce.contains("=")) {
			throw new IllegalArgumentException("nonce must not contain padding");
		}
		byte[] decoded;
		try {
			decoded = Base64.getUrlDecoder().decode(nonce);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("nonce must be valid unpadded base64url", e);
		}
		if (decoded.length < 16) {
			throw new IllegalArgumentException("nonce must carry at least 128 bits (16 bytes)");
		}
		var reencoded = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded);
		if (!reencoded.equals(nonce)) {
			throw new IllegalArgumentException("nonce is not canonically encoded unpadded base64url");
		}
	}

	private Response authenticate(Map<String, String> headers, String rawBody, long now) {
		var lowercased = lowercaseKeys(headers);
		var timestampHeader = lowercased.get(TIMESTAMP_HEADER);
		var signatureHeader = lowercased.get(SIGNATURE_HEADER);
		if (timestampHeader == null || signatureHeader == null) {
			return error(401, "missing signature headers");
		}

		long timestamp;
		try {
			timestamp = Long.parseLong(timestampHeader);
		} catch (NumberFormatException _) {
			return error(401, "malformed timestamp header");
		}

		if (!Signatures.verify(keys, timestamp, rawBody, signatureHeader, now)) {
			return error(401, "invalid or expired signature");
		}
		return null;
	}

	private Response yourTurn(JsonObject envelope) {
		var parsed = parseDecisionState(envelope, true);

		if (resignPolicy.shouldResign()) {
			// The record already models this answer; serializing it keeps the policy path and the strategy path from
			// drifting into two different wire shapes for the same decision.
			return new Response(200, GSON.toJson(TurnAction.resign()));
		}

		var legalMoves = legalMoves(parsed.gameId(), parsed.version(), parsed.dfen(), parsed.state(), parsed.clock());
		var mayOfferDraw = optionalBooleanTrue(parsed.state(), "mayOfferDraw");
		var context = new TurnContext(
				parsed.gameId(),
				parsed.seat(),
				parsed.version(),
				parsed.dfen(),
				parsed.clock(),
				legalMoves,
				mayOfferDraw,
				parsed.gameRules(),
				parsed.rulesVersion());

		TurnAction action;
		try {
			action = strategy.onTurn(context);
		} catch (RuntimeException _) {
			return error(500, ERROR_STRATEGY_FAILED);
		}
		if (action == null) {
			return error(500, ERROR_STRATEGY_NO_ACTION);
		}

		var body = new JsonObject();
		body.add("moves", GSON.toJsonTree(action.moves()));
		body.addProperty("offerDraw", action.offerDraw());
		if (action.isResign()) {
			body.addProperty(MEMBER_RESIGN, true);
		}
		return new Response(200, GSON.toJson(body));
	}

	private Response drawDecision(JsonObject envelope) {
		var parsed = parseDecisionState(envelope, false);
		var drawOffer = requiredObject(parsed.state(), "drawOffer");
		if (!requiredBoolean(drawOffer, "pending")) {
			throw new IllegalArgumentException("draw offer is not pending");
		}

		if (resignPolicy.shouldResign()) {
			return new Response(200, GSON.toJson(DrawAction.resign()));
		}

		var context = new DrawDecisionContext(
				parsed.gameId(), parsed.seat(), parsed.version(), parsed.dfen(), parsed.clock(),
				parsed.gameRules(), parsed.rulesVersion());

		DrawAction action;
		try {
			action = strategy.onDrawDecision(context);
		} catch (RuntimeException _) {
			return error(500, ERROR_STRATEGY_FAILED);
		}
		if (action == null) {
			return error(500, ERROR_STRATEGY_NO_ACTION);
		}

		var body = new JsonObject();
		body.addProperty("acceptDraw", action.acceptDraw());
		if (action.isResign()) {
			body.addProperty(MEMBER_RESIGN, true);
		}
		return new Response(200, GSON.toJson(body));
	}

	/**
	 * The resignation answer to a doubling delivery. Unlike the turn and draw answers, no record models it: both carry
	 * the episode's {@code decisionId}, which the action records do not hold, so the two answers are built here and
	 * differ only in which decision member they decline.
	 */
	private static Response resigningDoublingAnswer(String decisionId, String declinedMember) {
		var body = new JsonObject();
		body.addProperty(MEMBER_DECISION_ID, decisionId);
		body.addProperty(declinedMember, false);
		body.addProperty(MEMBER_RESIGN, true);
		return new Response(200, GSON.toJson(body));
	}

	private Response doubleOpportunity(JsonObject envelope) {
		var parsed = parseDecisionState(envelope, false);
		Validations.requireNoDice(parsed.dfen());
		requireNullOrAbsentLegalMoves(parsed.state());
		var doubling = parseDoublingState(parsed.state());

		if (resignPolicy.shouldResign()) {
			return resigningDoublingAnswer(doubling.decision().id(), MEMBER_OFFER_DOUBLE);
		}

		var context = new DoubleOpportunityContext(
				parsed.gameId(), parsed.seat(), parsed.version(), parsed.dfen(), parsed.clock(), doubling,
				parsed.gameRules(), parsed.rulesVersion());

		DoubleOfferAction action;
		try {
			action = strategy.onDoubleOpportunity(context);
		} catch (RuntimeException _) {
			return error(500, ERROR_STRATEGY_FAILED);
		}
		if (action == null) {
			return error(500, ERROR_STRATEGY_NO_ACTION);
		}

		var body = new JsonObject();
		body.addProperty(MEMBER_DECISION_ID, context.decisionId());
		body.addProperty(MEMBER_OFFER_DOUBLE, action.offerDouble());
		if (action.isResign()) {
			body.addProperty(MEMBER_RESIGN, true);
		}
		return new Response(200, GSON.toJson(body));
	}

	private Response doubleDecision(JsonObject envelope) {
		var parsed = parseDecisionState(envelope, false);
		Validations.requireNoDice(parsed.dfen());
		requireNullOrAbsentLegalMoves(parsed.state());
		var doubling = parseDoublingState(parsed.state());

		if (resignPolicy.shouldResign()) {
			return resigningDoublingAnswer(doubling.decision().id(), MEMBER_ACCEPT_DOUBLE);
		}

		var context = new DoubleDecisionContext(
				parsed.gameId(), parsed.seat(), parsed.version(), parsed.dfen(), parsed.clock(), doubling,
				parsed.gameRules(), parsed.rulesVersion());

		DoubleResponseAction action;
		try {
			action = strategy.onDoubleDecision(context);
		} catch (RuntimeException _) {
			return error(500, ERROR_STRATEGY_FAILED);
		}
		if (action == null) {
			return error(500, ERROR_STRATEGY_NO_ACTION);
		}

		var body = new JsonObject();
		body.addProperty(MEMBER_DECISION_ID, context.decisionId());
		body.addProperty(MEMBER_ACCEPT_DOUBLE, action.acceptDouble());
		if (action.isResign()) {
			body.addProperty(MEMBER_RESIGN, true);
		}
		return new Response(200, GSON.toJson(body));
	}

	private DecisionState parseDecisionState(JsonObject envelope, boolean expectedDicePending) {
		var gameId = requiredString(envelope, "gameId");
		var seat = requiredSeat(envelope, "seat");
		var state = requiredObject(envelope, "state");
		var version = requiredLong(state, FIELD_VERSION);
		var dfen = requiredString(state, "dfen");
		var activeSeat = requiredSeat(state, "activeSeat");
		var dicePending = requiredBoolean(state, "dicePending");
		if (!activeSeat.equals(seat) || dicePending != expectedDicePending) {
			throw new IllegalArgumentException("delivery state does not match its decision type");
		}
		var rulesVersion = state.get("rulesVersion");
		return new DecisionState(
				gameId, seat, version, dfen, state, clock(state, seat), gameRules(state),
				rulesVersion == null || rulesVersion.isJsonNull() ? null : requiredString(state, "rulesVersion"));
	}

	private static GameRules gameRules(JsonObject state) {
		var value = state.get("gameRules");
		if (value == null || value.isJsonNull()) {
			return null;
		}
		var rules = requiredObject(state, "gameRules");
		var number = rules.get("scharnaglNumber");
		return new GameRules(
				requiredString(rules, "presetId"),
				requiredString(rules, "profile"),
				requiredString(rules, "layout"),
				requiredString(rules, "rollPolicy"),
				Math.toIntExact(requiredLong(rules, "revision")),
				requiredString(rules, "initialDfen"),
				number == null || number.isJsonNull() ? null : Math.toIntExact(requiredLong(rules, "scharnaglNumber")));
	}

	/** Null intentionally distinguishes unknown moves from a confirmed empty auto-pass tree. */
	@SuppressWarnings("java:S1168")
	private List<List<String>> legalMoves(
			String gameId, long version, String dfen, JsonObject state, GameClock clock) {
		var element = state.get(FIELD_LEGAL_MOVES);
		if (element == null || element.isJsonNull()) {
			return legalMovesFetchEnabled ? fetchLegalMovesWithRetry(gameId, version, dfen, clock) : null;
		}
		if (!element.isJsonObject()) {
			throw new IllegalArgumentException(FIELD_LEGAL_MOVES + " must be an object or null");
		}
		return flattenLegalMoves(element.getAsJsonObject());
	}

	private static GameClock clock(JsonObject state, String seat) {
		if (!state.has(FIELD_CLOCKS) || state.get(FIELD_CLOCKS).isJsonNull()) {
			return null;
		}
		var clocks = requiredObject(state, FIELD_CLOCKS);
		var white = requiredLong(clocks, "white");
		var black = requiredLong(clocks, "black");
		if (white < 0 || black < 0) {
			throw new IllegalArgumentException("clock values must not be negative");
		}
		var own = seat.equals(SEAT_WHITE) ? white : black;
		var opponent = seat.equals(SEAT_WHITE) ? black : white;
		return new GameClock(own, opponent, fischerIncrementMillis(state));
	}

	/**
	 * Fetches and flattens the fallback move tree, retrying once if the first attempt fails and time remains before the
	 * turn deadline. Unavailable or stale data degrades to {@code null}.
	 */
	@SuppressWarnings("java:S1168")
	private List<List<String>> fetchLegalMovesWithRetry(
			String gameId, long expectedVersion, String expectedDfen, GameClock clock) {
		Long deadlineNanos = clock == null ? null : System.nanoTime() + clock.remainingMillis() * 1_000_000L;
		var firstTimeout = calculateTimeout(deadlineNanos);
		if (firstTimeout == null) {
			return null;
		}
		var moves = fetchLegalMovesOnce(gameId, expectedVersion, expectedDfen, firstTimeout);
		if (moves != null) {
			return moves;
		}
		// Retry once if time remains before the turn deadline
		var retryTimeout = calculateTimeout(deadlineNanos);
		if (retryTimeout == null) {
			return null;
		}
		return fetchLegalMovesOnce(gameId, expectedVersion, expectedDfen, retryTimeout);
	}

	private static Duration calculateTimeout(Long deadlineNanos) {
		if (deadlineNanos == null) {
			return FALLBACK_TIMEOUT;
		}
		var remainingNanos = deadlineNanos - System.nanoTime();
		if (remainingNanos <= 0) {
			return null;
		}
		var remainingDuration = Duration.ofNanos(remainingNanos);
		return remainingDuration.compareTo(FALLBACK_TIMEOUT) < 0 ? remainingDuration : FALLBACK_TIMEOUT;
	}

	@SuppressWarnings("java:S1168")
	private List<List<String>> fetchLegalMovesOnce(
			String gameId, long expectedVersion, String expectedDfen, Duration timeout) {
		try {
			var uri = URI.create(playApiBaseUrl + "/games/" + gameId + "/moves");
			var request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
			var response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() != 200) {
				return null;
			}
			var body = GSON.fromJson(response.body(), JsonObject.class);
			if (requiredLong(body, FIELD_VERSION) != expectedVersion
					|| !requiredString(body, "dfen").equals(expectedDfen)
					|| !requiredBoolean(body, "dicePending")) {
				return null;
			}
			return flattenLegalMoves(requiredObject(body, FIELD_LEGAL_MOVES));
		} catch (InterruptedException _) {
			Thread.currentThread().interrupt();
			return null;
		} catch (Exception _) {
			return null;
		}
	}

	private static List<List<String>> flattenLegalMoves(JsonObject tree) {
		var paths = new ArrayList<List<String>>();
		for (var entry : tree.entrySet()) {
			if (!entry.getValue().isJsonObject()) {
				throw new IllegalArgumentException("legal move branches must be objects");
			}
			var move = entry.getKey();
			var subtree = entry.getValue().getAsJsonObject();
			if (subtree.entrySet().isEmpty()) {
				paths.add(List.of(move));
			} else {
				for (var continuation : flattenLegalMoves(subtree)) {
					var path = new ArrayList<String>(continuation.size() + 1);
					path.add(move);
					path.addAll(continuation);
					paths.add(path);
				}
			}
		}
		return paths;
	}

	private static Long fischerIncrementMillis(JsonObject state) {
		if (!state.has(FIELD_TIME_CONTROL) || !state.get(FIELD_TIME_CONTROL).isJsonObject()) {
			return null;
		}
		var timeControl = state.getAsJsonObject(FIELD_TIME_CONTROL);
		if (!timeControl.has(VARIANT_FISCHER) || !timeControl.get(VARIANT_FISCHER).isJsonObject()) {
			return null;
		}
		var increment = timeControl.getAsJsonObject(VARIANT_FISCHER).get("incrementSeconds");
		if (increment == null || !increment.isJsonPrimitive() || !increment.getAsJsonPrimitive().isNumber()) {
			return null;
		}
		try {
			var seconds = exactLong(increment);
			return seconds < 0 ? null : Math.multiplyExact(seconds, 1000L);
		} catch (ArithmeticException | IllegalArgumentException _) {
			return null;
		}
	}

	private static String requiredString(JsonObject object, String field) {
		var element = object.get(field);
		if (element == null
				|| !element.isJsonPrimitive()
				|| !element.getAsJsonPrimitive().isString()
				|| element.getAsString().isBlank()) {
			throw new IllegalArgumentException(field + " must be a non-blank string");
		}
		return element.getAsString();
	}

	private static String requiredSeat(JsonObject object, String field) {
		var seat = requiredString(object, field);
		if (!seat.equals(SEAT_WHITE) && !seat.equals(SEAT_BLACK)) {
			throw new IllegalArgumentException(field + " must be White or Black");
		}
		return seat;
	}

	private static JsonObject requiredObject(JsonObject object, String field) {
		var element = object == null ? null : object.get(field);
		if (element == null || !element.isJsonObject()) {
			throw new IllegalArgumentException(field + " must be an object");
		}
		return element.getAsJsonObject();
	}

	private static long requiredLong(JsonObject object, String field) {
		var element = object.get(field);
		if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
			throw new IllegalArgumentException(field + " must be an integer");
		}
		try {
			return exactLong(element);
		} catch (ArithmeticException | NumberFormatException e) {
			throw new IllegalArgumentException(field + " must be an integer", e);
		}
	}

	private static long exactLong(JsonElement element) {
		return new BigDecimal(element.getAsString()).longValueExact();
	}

	private static boolean requiredBoolean(JsonObject object, String field) {
		var element = object.get(field);
		if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) {
			throw new IllegalArgumentException(field + " must be a boolean");
		}
		return element.getAsBoolean();
	}

	private static boolean optionalBooleanTrue(JsonObject object, String field) {
		var element = object.get(field);
		return element != null
				&& element.isJsonPrimitive()
				&& element.getAsJsonPrimitive().isBoolean()
				&& element.getAsBoolean();
	}

	private static DoublingState parseDoublingState(JsonObject state) {
		var doubling = requiredObject(state, "doubling");
		var currency = requiredString(doubling, "currency");
		if (!currency.equals(DoublingState.CURRENCY_PLAY_CREDIT)) {
			throw new IllegalArgumentException("currency must be " + DoublingState.CURRENCY_PLAY_CREDIT);
		}
		var initialStake = requiredPositiveLong(doubling, "initialStake");
		var currentStake = requiredPositiveLong(doubling, "currentStake");
		var cubeValue = Math.toIntExact(requiredLong(doubling, "cubeValue"));
		if (!DoublingState.VALID_CUBE_VALUES.contains(cubeValue)) {
			throw new IllegalArgumentException("invalid cubeValue");
		}
		String cubeOwner;
		if (cubeValue == 1) {
			if (doubling.has(FIELD_CUBE_OWNER) && !doubling.get(FIELD_CUBE_OWNER).isJsonNull()) {
				throw new IllegalArgumentException("centered cube (cubeValue == 1) must have null cubeOwner");
			}
			cubeOwner = null;
		} else {
			cubeOwner = requiredSeat(doubling, FIELD_CUBE_OWNER);
		}
		var maximumMultiplier = Math.toIntExact(requiredLong(doubling, "maximumMultiplier"));
		if (!DoublingState.VALID_MULTIPLIERS.contains(maximumMultiplier)) {
			throw new IllegalArgumentException("invalid maximumMultiplier");
		}
		var mayOfferDouble = requiredBoolean(doubling, "mayOfferDouble");
		var turnSeat = requiredSeat(doubling, "turnSeat");
		var decisionElement = doubling.get("decision");
		if (decisionElement == null || decisionElement.isJsonNull() || !decisionElement.isJsonObject()) {
			throw new IllegalArgumentException("decision must be an object");
		}
		var decision = parseDoublingDecision(decisionElement.getAsJsonObject(), currentStake);
		return new DoublingState(
				currency,
				initialStake,
				currentStake,
				cubeValue,
				cubeOwner,
				maximumMultiplier,
				mayOfferDouble,
				turnSeat,
				decision);
	}

	private static DoublingDecision parseDoublingDecision(JsonObject object, long currentStake) {
		var id = requiredString(object, "id");
		var kind = requiredString(object, "kind");
		var seat = requiredSeat(object, "seat");
		var proposedStake = requiredPositiveLong(object, "proposedStake");
		if (proposedStake != currentStake * 2) {
			throw new IllegalArgumentException("proposedStake must be currentStake * 2");
		}
		if (kind.equals(DoublingDecision.KIND_OFFER)) {
			return new DoublingDecision.Offer(id, seat, proposedStake);
		} else if (kind.equals(DoublingDecision.KIND_RESPONSE)) {
			var offeredBy = requiredSeat(object, "offeredBy");
			return new DoublingDecision.Response(id, seat, offeredBy, proposedStake);
		} else {
			throw new IllegalArgumentException("unrecognized decision kind: " + kind);
		}
	}

	private static long requiredPositiveLong(JsonObject object, String field) {
		var value = requiredLong(object, field);
		if (value < 1) {
			throw new IllegalArgumentException(field + " must be at least 1");
		}
		return value;
	}

	private static void requireNullOrAbsentLegalMoves(JsonObject state) {
		if (state.has(FIELD_LEGAL_MOVES) && !state.get(FIELD_LEGAL_MOVES).isJsonNull()) {
			throw new IllegalArgumentException(FIELD_LEGAL_MOVES + " must be null in pre-roll states");
		}
	}

	private static String normalizeBaseUrl(String url) {
		var target = url == null ? DEFAULT_PLAY_API_BASE_URL : url;
		return stripTrailingSlash(target);
	}

	private static String stripTrailingSlash(String url) {
		return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}

	private static Map<String, String> lowercaseKeys(Map<String, String> headers) {
		var result = new HashMap<String, String>();
		if (headers != null) {
			headers.forEach((key, value) -> result.put(key.toLowerCase(Locale.ROOT), value));
		}
		return result;
	}

	private static Response error(int status, String message) {
		var body = new JsonObject();
		body.addProperty("error", message);
		return new Response(status, GSON.toJson(body));
	}

	private record DecisionState(
			String gameId, String seat, long version, String dfen, JsonObject state, GameClock clock,
			GameRules gameRules, String rulesVersion) {}
}
