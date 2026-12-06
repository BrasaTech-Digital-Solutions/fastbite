package es.brasatech.fastbite.domain.fiscal;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;

import java.util.Locale;

/**
 * Why the customer of an invoice was corrected: a reason from a short list and an optional note,
 * required for {@link Code#OTHER}. It is kept with the corrective invoice as one readable text in
 * Spanish, the language of the records an inspector reads, such as "NIF erróneo: faltaba una cifra";
 * the screens show it in the user's language by reading the reason back from that text.
 *
 * @param note what the manager adds, or null
 */
public record CustomerCorrectionReason(Code code, String note) {

    /** Longest note: with the longest reason and its separator, the text stays within 200 characters. */
    public static final int NOTE_MAX = 170;

    private static final String SEPARATOR = ": ";

    /** The reasons a manager chooses from. */
    public enum Code {
        WRONG_TAX_ID("NIF erróneo"),
        WRONG_CUSTOMER("Cliente equivocado"),
        WRONG_NAME_OR_ADDRESS("Nombre o dirección erróneos"),
        OTHER("Otro");

        private final String stored;

        Code(String stored) {
            this.stored = stored;
        }

        /** How the reason is written in the stored text, in Spanish whatever the user's language. */
        public String stored() {
            return stored;
        }

        public String messageKey() {
            return "ticket.correctionReason." + name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * The reason a manager gave.
     *
     * @throws LocalizedRejection if no known reason was chosen, "other" has no note or the note is too long
     */
    public static CustomerCorrectionReason of(String code, String note) {
        Code chosen = null;
        if (code != null) {
            for (Code candidate : Code.values()) {
                if (candidate.name().equalsIgnoreCase(code.strip())) {
                    chosen = candidate;
                }
            }
        }
        if (chosen == null) {
            throw new LocalizedRejection("ticket.error.correctReason", "Choose why the customer is corrected");
        }
        String text = note == null || note.isBlank() ? null : note.strip().replaceAll("\\s+", " ");
        if (chosen == Code.OTHER && text == null) {
            throw new LocalizedRejection("ticket.error.correctReasonNote", "Say what was wrong on the invoice");
        }
        if (text != null && text.length() > NOTE_MAX) {
            throw new LocalizedRejection("ticket.error.correctReasonLong",
                    "Keep the note to " + NOTE_MAX + " characters", NOTE_MAX);
        }
        return new CustomerCorrectionReason(chosen, text);
    }

    /** The text kept with the corrective invoice, such as "NIF erróneo" or "Otro: dirección de otra sede". */
    public String stored() {
        return note == null ? code.stored() : code.stored() + SEPARATOR + note;
    }

    /** Reads a stored text back, or null for a text that did not come from a reason, such as a refund's. */
    public static CustomerCorrectionReason parse(String stored) {
        if (stored == null) {
            return null;
        }
        for (Code candidate : Code.values()) {
            if (stored.equals(candidate.stored())) {
                return new CustomerCorrectionReason(candidate, null);
            }
            if (stored.startsWith(candidate.stored() + SEPARATOR)) {
                return new CustomerCorrectionReason(candidate, stored.substring(candidate.stored().length() + SEPARATOR.length()));
            }
        }
        return null;
    }
}
