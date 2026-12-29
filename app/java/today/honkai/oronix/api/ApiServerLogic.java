package today.honkai.oronix.api;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-JVM wire codec, request JSON parser, action-token extractor, and host status formatter
 * for the {@code jx_vapi_proto.h} {@code SOCK_SEQPACKET} + {@code SCM_RIGHTS} protocol.
 *
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class ApiServerLogic {
    public static final int VAPI_MAGIC = 0x41504931; /* "API1" */
    public static final int VAPI_PROTO_VER = 1;
    public static final int VAPI_HDR_SIZE = 24;
    public static final int VAPI_MAX_PAYLOAD_LEN = 65536;
    public static final int VAPI_MAX_PACKET_BYTES = VAPI_HDR_SIZE + VAPI_MAX_PAYLOAD_LEN;

    public static final int VAPI_MSG_REQ = 1;
    public static final int VAPI_MSG_RESP = 2;
    public static final int VAPI_MSG_EVENT = 3;
    public static final int VAPI_MSG_CANCEL = 4;

    public static final int VAPI_FLAG_HAS_FD = 1 << 0;
    public static final int VAPI_FLAG_STREAM = 1 << 1;
    public static final int VAPI_FLAG_EOF = 1 << 2;
    public static final int VAPI_FLAG_ACTION_WAIT = 1 << 3;

    public static final int VAPI_EVENT_DATA = 1;
    public static final int VAPI_EVENT_ACTION_REQUIRED = 2;
    public static final int VAPI_EVENT_PROGRESS = 3;

    public static final int VAPI_DEFAULT_TIMEOUT_MS = 15000;
    public static final int VAPI_ACTION_TIMEOUT_MS = 65000;

    private ApiServerLogic() {}

    public static final class PacketHeader {
        public final int magic;
        public final int version;
        public final int msgType;
        public final int flags;
        public final int reqId;
        public final int err;
        public final int payloadLen;

        public PacketHeader(
                int magic,
                int version,
                int msgType,
                int flags,
                int reqId,
                int err,
                int payloadLen) {
            this.magic = magic;
            this.version = version;
            this.msgType = msgType;
            this.flags = flags;
            this.reqId = reqId;
            this.err = err;
            this.payloadLen = payloadLen;
        }
    }

    public static final class ParsedRequest {
        public final String method;
        public final String paramsJson;

        public ParsedRequest(String method, String paramsJson) {
            this.method = method;
            this.paramsJson = paramsJson != null ? paramsJson : "{}";
        }
    }

    public static boolean isValidMsgType(int msgType) {
        return msgType == VAPI_MSG_REQ
            || msgType == VAPI_MSG_RESP
            || msgType == VAPI_MSG_EVENT
            || msgType == VAPI_MSG_CANCEL;
    }

    /**
     * Parses a 24-byte little-endian {@code struct vapi_msg_hdr} from a complete datagram slice.
     * Validates magic, protocol version, message type, payload size bound, and exact packet length.
     * Returns {@code null} on any mismatch.
     */
    public static PacketHeader parseHeader(byte[] buf, int off, int len) {
        if (buf == null || off < 0 || len < VAPI_HDR_SIZE || off > buf.length || len > buf.length - off) {
            return null;
        }
        int magic = readLe32(buf, off);
        int version = readLe16(buf, off + 4);
        int msgType = readLe16(buf, off + 6);
        int flags = readLe32(buf, off + 8);
        int reqId = readLe32(buf, off + 12);
        int err = readLe32(buf, off + 16);
        int payloadLen = readLe32(buf, off + 20);
        if (magic != VAPI_MAGIC || version != VAPI_PROTO_VER || !isValidMsgType(msgType)) {
            return null;
        }
        if (payloadLen < 0 || payloadLen > VAPI_MAX_PAYLOAD_LEN) {
            return null;
        }
        if (len != VAPI_HDR_SIZE + payloadLen) {
            return null;
        }
        return new PacketHeader(magic, version, msgType, flags, reqId, err, payloadLen);
    }

    /**
     * Encodes a 24-byte little-endian {@code struct vapi_msg_hdr} followed by UTF-8 JSON payload
     * bounded cleanly at {@link #VAPI_MAX_PAYLOAD_LEN} without splitting multibyte UTF-8 sequences.
     */
    public static byte[] encodePacket(int msgType, int flags, int reqId, int err, String jsonPayload) {
        byte[] raw = (jsonPayload != null && !jsonPayload.isEmpty())
            ? jsonPayload.getBytes(StandardCharsets.UTF_8)
            : new byte[0];
        int payloadLen = clampUtf8Length(raw, VAPI_MAX_PAYLOAD_LEN);
        return buildPacketBytes(msgType, flags, reqId, err, raw, payloadLen);
    }

    /**
     * Encodes a terminal {@link #VAPI_MSG_RESP} packet carrying {@link #VAPI_FLAG_EOF} and
     * optional {@link #VAPI_FLAG_HAS_FD}, mapping {@code resultCode} to a Linux negative errno.
     * If {@code jsonPayload} exceeds {@link #VAPI_MAX_PAYLOAD_LEN} UTF-8 bytes, degrades cleanly
     * to an {@link ApiBridgeLogic#ERR_INTERNAL} JSON error response (dropping {@code HAS_FD}).
     */
    public static byte[] encodeRespPacket(int reqId, int resultCode, String jsonPayload, boolean hasFd) {
        String body = jsonPayload;
        if (body == null || body.isEmpty()) {
            body = (resultCode == ApiBridgeLogic.RESULT_OK)
                ? "{\"ok\":true,\"code\":0,\"data\":{}}"
                : ApiBridgeLogic.buildErrorJson(resultCode, ApiBridgeLogic.resultCodeName(resultCode));
        }
        byte[] raw = body.getBytes(StandardCharsets.UTF_8);
        if (raw.length > VAPI_MAX_PAYLOAD_LEN) {
            return encodeErrorRespPacket(
                reqId, ApiBridgeLogic.ERR_INTERNAL, "Response payload exceeds max size");
        }
        int flags = VAPI_FLAG_EOF | (hasFd ? VAPI_FLAG_HAS_FD : 0);
        int err = ApiBridgeLogic.resultCodeToErrno(resultCode);
        return buildPacketBytes(VAPI_MSG_RESP, flags, reqId, err, raw, raw.length);
    }

    /**
     * Encodes an intermediate {@link #VAPI_MSG_EVENT} packet, setting
     * {@link #VAPI_FLAG_ACTION_WAIT} automatically for {@link #VAPI_EVENT_ACTION_REQUIRED}.
     */
    public static byte[] encodeEventPacket(int reqId, int eventType, String jsonPayload) {
        int flags = (eventType == VAPI_EVENT_ACTION_REQUIRED) ? VAPI_FLAG_ACTION_WAIT : 0;
        String body = (jsonPayload != null && !jsonPayload.isEmpty())
            ? jsonPayload
            : ("{\"event_type\":" + eventType + ",\"data\":{}}");
        return encodePacket(VAPI_MSG_EVENT, flags, reqId, 0, body);
    }

    /**
     * Encodes a terminal error {@link #VAPI_MSG_RESP} packet with a standard
     * {@link ApiBridgeLogic#buildErrorJson(int, String)} envelope.
     */
    public static byte[] encodeErrorRespPacket(int reqId, int resultCode, String message) {
        int errCode = (resultCode == ApiBridgeLogic.RESULT_OK)
            ? ApiBridgeLogic.ERR_INTERNAL
            : resultCode;
        return encodeRespPacket(reqId, errCode, ApiBridgeLogic.buildErrorJson(errCode, message), false);
    }

    /**
     * Parses a guest request JSON slice from a packet buffer.
     * Returns {@code null} on invalid bounds, malformed JSON, invalid method, or non-object params.
     */
    public static ParsedRequest parseRequestJson(byte[] buf, int off, int len) {
        if (buf == null || off < 0 || len <= 0 || len > VAPI_MAX_PAYLOAD_LEN
                || off > buf.length || len > buf.length - off) {
            return null;
        }
        return parseRequestJson(new String(buf, off, len, StandardCharsets.UTF_8));
    }

    /**
     * Parses a guest request JSON object {@code {"method":"...","params":{...}}}.
     * Missing or {@code null} {@code params} defaults to {@code "{}"}; non-object {@code params}
     * or invalid method names are rejected by returning {@code null}.
     */
    public static ParsedRequest parseRequestJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        Map<String, Object> root;
        try {
            root = ApiBridgeLogic.parseJsonObject(json);
        } catch (IllegalArgumentException bad) {
            return null;
        }
        Object methodObj = root.get("method");
        if (!(methodObj instanceof String)) {
            return null;
        }
        String method = (String) methodObj;
        if (!ApiBridgeLogic.isValidMethodName(method)) {
            return null;
        }
        String paramsJson;
        if (!root.containsKey("params") || root.get("params") == null) {
            paramsJson = "{}";
        } else {
            Object paramsObj = root.get("params");
            if (!(paramsObj instanceof Map<?, ?>)) {
                return null;
            }
            try {
                paramsJson = ApiBridgeLogic.toJson(paramsObj);
            } catch (IllegalArgumentException badDepth) {
                return null;
            }
            if (paramsJson.length() > ApiBridgeLogic.MAX_JSON_BYTES) {
                return null;
            }
        }
        return new ParsedRequest(method, paramsJson);
    }

    /**
     * Extracts and validates the 32-char lowercase hex {@code action_token} from an
     * {@link ApiBridgeLogic#EVENT_ACTION_REQUIRED} JSON payload, accepting both nested
     * {@code {"event_type":2,"data":{"action_token":"..."}}} and top-level
     * {@code {"action_token":"..."}}. Returns {@code null} if absent or invalid.
     */
    public static String extractActionToken(String eventJson) {
        if (eventJson == null || eventJson.trim().isEmpty()) {
            return null;
        }
        Map<String, Object> root;
        try {
            root = ApiBridgeLogic.parseJsonObject(eventJson);
        } catch (IllegalArgumentException bad) {
            return null;
        }
        Object dataObj = root.get("data");
        if (dataObj instanceof Map<?, ?>) {
            Object nestedTok = ((Map<?, ?>) dataObj).get("action_token");
            if (nestedTok instanceof String && ApiBridgeLogic.isValidActionToken((String) nestedTok)) {
                return (String) nestedTok;
            }
        }
        Object topTok = root.get("action_token");
        if (topTok instanceof String && ApiBridgeLogic.isValidActionToken((String) topTok)) {
            return (String) topTok;
        }
        return null;
    }

    /**
     * Strips single-use {@code action_token} fields before forwarding an
     * {@link #VAPI_EVENT_ACTION_REQUIRED} notification to the guest container, while keeping
     * {@code event_type} and non-secret metadata intact so the CLI can extend its deadline.
     */
    public static String redactActionToken(String eventJson) {
        if (eventJson == null || eventJson.trim().isEmpty()) {
            return "{\"event_type\":" + VAPI_EVENT_ACTION_REQUIRED + ",\"data\":{}}";
        }
        Map<String, Object> root;
        try {
            root = ApiBridgeLogic.parseJsonObject(eventJson);
        } catch (IllegalArgumentException bad) {
            return "{\"event_type\":" + VAPI_EVENT_ACTION_REQUIRED + ",\"data\":{}}";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : root.entrySet()) {
            String k = e.getKey();
            if ("action_token".equals(k) || "actionToken".equals(k)) {
                continue;
            }
            Object v = e.getValue();
            if ("data".equals(k) && v instanceof Map<?, ?>) {
                Map<String, Object> cleanData = new LinkedHashMap<>();
                for (Map.Entry<?, ?> de : ((Map<?, ?>) v).entrySet()) {
                    if (de.getKey() == null) continue;
                    String dk = String.valueOf(de.getKey());
                    if ("action_token".equals(dk) || "actionToken".equals(dk)) {
                        continue;
                    }
                    cleanData.put(dk, de.getValue());
                }
                out.put(k, cleanData);
            } else {
                out.put(k, v);
            }
        }
        if (!out.containsKey("event_type")) {
            out.put("event_type", Integer.valueOf(VAPI_EVENT_ACTION_REQUIRED));
        }
        return ApiBridgeLogic.toJson(out);
    }

    /**
     * Builds the host {@code system.status} JSON envelope matching {@code ApiBridgeHub}'s
     * {@code {"ok":true,"code":0,"data":{...}}} format.
     */
    public static String buildSystemStatusJson(
            String companionState,
            boolean enabledInOronix,
            boolean installed,
            boolean signatureValid,
            boolean bound,
            int protocolVersion,
            int statusFlags,
            int domainPolicyPacked,
            int activeCalls) {
        String safeState = (companionState != null && !companionState.isEmpty())
            ? ApiBridgeLogic.sanitizeSingleLine(companionState, 64)
            : "unknown";
        int effProto = bound ? Math.max(0, protocolVersion) : 0;
        int effFlags = bound ? statusFlags : 0;
        int effCalls = Math.max(0, activeCalls);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("companion_state", safeState);
        data.put("enabled_in_oronix", Boolean.valueOf(enabledInOronix));
        data.put("installed", Boolean.valueOf(installed));
        data.put("signature_valid", Boolean.valueOf(signatureValid));
        data.put("bound", Boolean.valueOf(bound));
        data.put("protocol_version", Integer.valueOf(effProto));
        data.put("status_flags", Integer.valueOf(effFlags));
        data.put("global_enabled", Boolean.valueOf(bound && (effFlags & ApiBridgeLogic.STATUS_GLOBAL_ENABLED) != 0));
        data.put("fgs_active", Boolean.valueOf(bound && (effFlags & ApiBridgeLogic.STATUS_FGS_ACTIVE) != 0));
        data.put("active_calls", Integer.valueOf(effCalls));
        data.put("domains", bound ? buildDomainsMap(domainPolicyPacked) : Collections.emptyMap());

        Map<String, Object> env = new LinkedHashMap<>();
        env.put("ok", Boolean.TRUE);
        env.put("code", Integer.valueOf(ApiBridgeLogic.RESULT_OK));
        env.put("data", data);
        return ApiBridgeLogic.toJson(env);
    }

    private static Map<String, Object> buildDomainsMap(int packed) {
        Map<String, Object> domains = new LinkedHashMap<>();
        for (int d = 0; d < ApiBridgeLogic.DOMAIN_COUNT; d++) {
            int p = ApiBridgeLogic.unpackDomainPolicy(packed, d);
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("id", Integer.valueOf(d));
            dm.put("policy", ApiBridgeLogic.policyName(p));
            dm.put("policy_code", Integer.valueOf(p));
            domains.put(ApiBridgeLogic.domainName(d), dm);
        }
        return domains;
    }

    private static byte[] buildPacketBytes(
            int msgType, int flags, int reqId, int err, byte[] payload, int payloadLen) {
        byte[] out = new byte[VAPI_HDR_SIZE + payloadLen];
        writeLe32(out, 0, VAPI_MAGIC);
        writeLe16(out, 4, VAPI_PROTO_VER);
        writeLe16(out, 6, msgType);
        writeLe32(out, 8, flags);
        writeLe32(out, 12, reqId);
        writeLe32(out, 16, err);
        writeLe32(out, 20, payloadLen);
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, out, VAPI_HDR_SIZE, payloadLen);
        }
        return out;
    }

    private static int clampUtf8Length(byte[] raw, int maxBytes) {
        if (raw == null || raw.length == 0 || maxBytes <= 0) return 0;
        if (raw.length <= maxBytes) return raw.length;
        int len = maxBytes;
        /* Back up past any trailing UTF-8 continuation bytes (10xxxxxx) and the incomplete lead byte. */
        while (len > 0 && (raw[len] & 0xC0) == 0x80) {
            len--;
        }
        return len;
    }

    static int readLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    static int readLe32(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    static void writeLe16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    static void writeLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }
}
