package tdg.oculuswirelessadb.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Process-local STOP receipts, independent of the active sequence and UI state.
 * The caller holds stopAllRequestLock across lookup, reservation and remember.
 */
final class StopRequestHistory {
    private static final int CAPACITY = 256;
    private static final long LIFETIME_MS = 120_000L;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private final Map<String, Receipt> entries = new LinkedHashMap<>();

    private static final class Receipt {
        final String operationId;
        final long created;

        Receipt(String operationId, long created) {
            this.operationId = operationId;
            this.created = created;
        }
    }

    static boolean valid(Object value) {
        return value instanceof String && ID.matcher((String) value).matches();
    }

    String find(String id, long now) {
        Receipt receipt = entries.get(id);
        if (receipt == null) return null;
        if (now < receipt.created || now - receipt.created >= LIFETIME_MS) {
            entries.remove(id);
            return null;
        }
        return receipt.operationId;
    }

    void remember(String id, String operationId, long now) {
        if (find(id, now) != null) return;
        if (entries.size() >= CAPACITY) {
            entries.remove(entries.keySet().iterator().next());
        }
        entries.put(id, new Receipt(operationId, now));
    }
}
