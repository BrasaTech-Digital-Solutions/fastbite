package es.brasatech.fastbite.domain.fiscal;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline check of an EU VAT number (NIF-IVA, AEAT list L7 type 02): the shape the AEAT expects for each
 * member state and Northern Ireland, and the check digit where its algorithm is published and verified
 * against published numbers. It never asks VIES, so a well formed number may still not be registered.
 *
 * <p>Numbers are written with their country prefix, as the AEAT asks for {@code IDOtro/ID} with type 02:
 * {@code FR04409414364}, {@code EL039868210} for Greece (ISO GR). Only new numbers go through here:
 * stored tickets are never checked again.
 */
public final class EuVatNumber {

    /** The shape of the number after the prefix, per prefix (AEAT "Formato NIF-IVA" table). */
    private static final Map<String, Pattern> FORMATS = Map.ofEntries(
            Map.entry("AT", Pattern.compile("U\\d{8}")),
            Map.entry("BE", Pattern.compile("[01]\\d{9}")),
            Map.entry("BG", Pattern.compile("\\d{9,10}")),
            Map.entry("CY", Pattern.compile("\\d{8}[A-Z]")),
            Map.entry("CZ", Pattern.compile("\\d{8,10}")),
            Map.entry("DE", Pattern.compile("[1-9]\\d{8}")),
            Map.entry("DK", Pattern.compile("[1-9]\\d{7}")),
            Map.entry("EE", Pattern.compile("10\\d{7}")),
            Map.entry("EL", Pattern.compile("\\d{9}")),
            Map.entry("FI", Pattern.compile("\\d{8}")),
            Map.entry("FR", Pattern.compile("[0-9A-HJ-NP-Z]{2}\\d{9}")),
            Map.entry("HR", Pattern.compile("\\d{11}")),
            Map.entry("HU", Pattern.compile("\\d{8}")),
            Map.entry("IE", Pattern.compile("\\d{7}[A-W][A-IW]?|\\d[A-Z+*]\\d{5}[A-W]")),
            Map.entry("IT", Pattern.compile("\\d{11}")),
            Map.entry("LT", Pattern.compile("\\d{9}|\\d{12}")),
            Map.entry("LU", Pattern.compile("\\d{8}")),
            Map.entry("LV", Pattern.compile("\\d{11}")),
            Map.entry("MT", Pattern.compile("[1-9]\\d{7}")),
            Map.entry("NL", Pattern.compile("\\d{9}B\\d{2}")),
            Map.entry("PL", Pattern.compile("\\d{10}")),
            Map.entry("PT", Pattern.compile("[1-9]\\d{8}")),
            Map.entry("RO", Pattern.compile("[1-9]\\d{1,9}")),
            Map.entry("SE", Pattern.compile("\\d{10}01")),
            Map.entry("SI", Pattern.compile("[1-9]\\d{7}")),
            Map.entry("SK", Pattern.compile("[1-9]\\d[2-47-9]\\d{7}")),
            Map.entry("XI", Pattern.compile("\\d{9}|\\d{12}|(GD|HA)\\d{3}")));

    /** Check digits, per prefix, for the countries whose algorithm is verified; the rest are checked for shape only. */
    private static final Map<String, Predicate<String>> CHECKS = Map.ofEntries(
            Map.entry("AT", EuVatNumber::austria),
            Map.entry("BE", n -> 97 - Long.parseLong(n.substring(0, 8)) % 97 == Integer.parseInt(n.substring(8))),
            Map.entry("DE", n -> mod11And10(n.substring(0, 8)) == digit(n, 8)),
            Map.entry("DK", n -> weighted(n, 2, 7, 6, 5, 4, 3, 2, 1) % 11 == 0),
            Map.entry("EE", n -> (10 - weighted(n, 3, 7, 1, 3, 7, 1, 3, 7) % 10) % 10 == digit(n, 8)),
            Map.entry("EL", n -> weighted(n, 256, 128, 64, 32, 16, 8, 4, 2) % 11 % 10 == digit(n, 8)),
            Map.entry("FI", n -> weighted(n, 7, 9, 10, 5, 8, 4, 2, 1) % 11 == 0),
            Map.entry("FR", EuVatNumber::france),
            Map.entry("HR", n -> mod11And10(n.substring(0, 10)) == digit(n, 10)),
            Map.entry("HU", n -> weighted(n, 9, 7, 3, 1, 9, 7, 3, 1) % 10 == 0),
            Map.entry("IE", EuVatNumber::ireland),
            Map.entry("IT", n -> !n.startsWith("0000000") && luhn(n)),
            Map.entry("LU", n -> Integer.parseInt(n.substring(0, 6)) % 89 == Integer.parseInt(n.substring(6))),
            Map.entry("MT", n -> weighted(n, 3, 4, 6, 7, 8, 9, 10, 1) % 37 == 0),
            Map.entry("NL", EuVatNumber::netherlands),
            Map.entry("PL", n -> {
                int rest = weighted(n, 6, 5, 7, 2, 3, 4, 5, 6, 7) % 11;
                return rest != 10 && rest == digit(n, 9);
            }),
            Map.entry("PT", n -> {
                int check = 11 - weighted(n, 9, 8, 7, 6, 5, 4, 3, 2) % 11;
                return (check >= 10 ? 0 : check) == digit(n, 8);
            }),
            Map.entry("RO", n -> {
                String padded = "0".repeat(10 - n.length()) + n;
                return weighted(padded, 7, 5, 3, 2, 1, 7, 5, 3, 2) * 10 % 11 % 10 == digit(padded, 9);
            }),
            Map.entry("SE", n -> luhn(n.substring(0, 10))),
            Map.entry("SI", n -> {
                int check = 11 - weighted(n, 8, 7, 6, 5, 4, 3, 2) % 11;
                return check != 11 && (check == 10 ? 0 : check) == digit(n, 7);
            }),
            Map.entry("SK", n -> Long.parseLong(n) % 11 == 0));

    private static final Pattern OLD_IRISH = Pattern.compile("(\\d)[A-Z+*](\\d{5})([A-W])");
    private static final Pattern IRISH = Pattern.compile("(\\d{7})([A-W])([A-IW]?)");

    private EuVatNumber() {
    }

    /** True for the countries whose customers may be identified by a VAT number here: EU27 and Northern Ireland. */
    public static boolean covers(String country) {
        return RecipientIdType.isEu(country);
    }

    /** True when the check digit is verified for the country, not only the shape. */
    public static boolean checksDigit(String country) {
        return CHECKS.containsKey(prefix(country));
    }

    /** The VAT prefix of an ISO country: EL for Greece, the ISO code otherwise. */
    public static String prefix(String country) {
        return "GR".equals(country) ? "EL" : country;
    }

    /**
     * The number as the AEAT takes it, with its country prefix, upper case and without spaces, dots, dashes or brackets;
     * throws for the cashier when it is not a valid VAT number of the customer's country.
     */
    public static String normalised(String country, String number) {
        String prefix = prefix(country);
        Pattern format = FORMATS.get(prefix);
        if (format == null) {
            throw invalid(country);
        }
        String plain = number == null ? "" : number.strip().toUpperCase(Locale.ROOT).replaceAll("[\\s.\\-/,()]", "");
        for (String body : candidates(country, prefix, plain)) {
            if ("BE".equals(prefix) && body.matches("\\d{9}")) {
                // Belgian numbers issued before 2007 had nine digits; they are written with a leading 0
                body = "0" + body;
            }
            if (format.matcher(body).matches()) {
                if (!CHECKS.getOrDefault(prefix, n -> true).test(body)) {
                    throw invalid(country);
                }
                return prefix + body;
            }
        }
        throw invalid(country);
    }

    /** The number without its prefix (written with it or not; GR is taken for Greece too), then as written. */
    private static Set<String> candidates(String country, String prefix, String plain) {
        if (plain.startsWith(prefix)) {
            return orderedSet(plain.substring(prefix.length()), plain);
        }
        if ("GR".equals(country) && plain.startsWith("GR")) {
            return orderedSet(plain.substring(2), plain);
        }
        return Set.of(plain);
    }

    private static Set<String> orderedSet(String first, String second) {
        return new java.util.LinkedHashSet<>(java.util.List.of(first, second));
    }

    private static LocalizedRejection invalid(String country) {
        return new LocalizedRejection("recipient.error.vatInvalid",
                "The EU VAT number is not valid for " + country + ". Check it with the customer.",
                Locale.of("", country));
    }

    private static boolean austria(String n) {
        int sum = 0;
        for (int i = 0; i < 7; i++) {
            int d = digit(n, i + 1);
            if (i % 2 == 0) {
                sum += d;
            } else {
                sum += 2 * d / 10 + 2 * d % 10;
            }
        }
        return (96 - sum) % 10 == digit(n, 8);
    }

    /** The two-character key of a numeric French number depends on its SIREN; letter keys are checked for shape only. */
    private static boolean france(String n) {
        String key = n.substring(0, 2);
        if (!key.chars().allMatch(Character::isDigit)) {
            return true;
        }
        long siren = Long.parseLong(n.substring(2));
        return Integer.parseInt(key) == (12 + 3 * (siren % 97)) % 97;
    }

    private static boolean ireland(String n) {
        Matcher old = OLD_IRISH.matcher(n);
        String modern = old.matches() ? "0" + old.group(2) + old.group(1) + old.group(3) : n;
        Matcher irish = IRISH.matcher(modern);
        if (!irish.matches()) {
            return false;
        }
        int sum = weighted(irish.group(1), 8, 7, 6, 5, 4, 3, 2);
        if (!irish.group(3).isEmpty()) {
            sum += 9 * "WABCDEFGHI".indexOf(irish.group(3).charAt(0));
        }
        return "WABCDEFGHIJKLMNOPQRSTUV".charAt(sum % 23) == irish.group(2).charAt(0);
    }

    /** Companies have an eleven-test number; sole traders since 2020 a number checked by ISO 7064 mod 97 with NL. */
    private static boolean netherlands(String n) {
        int rest = weighted(n, 9, 8, 7, 6, 5, 4, 3, 2) % 11;
        if (rest != 10 && rest == digit(n, 8)) {
            return true;
        }
        StringBuilder digits = new StringBuilder();
        for (char c : ("NL" + n).toCharArray()) {
            digits.append(Character.isLetter(c) ? String.valueOf(c - 'A' + 10) : String.valueOf(c));
        }
        return new java.math.BigInteger(digits.toString()).mod(java.math.BigInteger.valueOf(97)).intValue() == 1;
    }

    /** ISO 7064 MOD 11,10: the check digit of the given digits. */
    private static int mod11And10(String digits) {
        int product = 10;
        for (int i = 0; i < digits.length(); i++) {
            int sum = (digit(digits, i) + product) % 10;
            if (sum == 0) {
                sum = 10;
            }
            product = 2 * sum % 11;
        }
        return (11 - product) % 10;
    }

    private static boolean luhn(String digits) {
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int d = digit(digits, digits.length() - 1 - i);
            if (i % 2 == 1) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
        }
        return sum % 10 == 0;
    }

    private static int weighted(String digits, int... weights) {
        int sum = 0;
        for (int i = 0; i < weights.length; i++) {
            sum += weights[i] * digit(digits, i);
        }
        return sum;
    }

    private static int digit(String digits, int index) {
        return digits.charAt(index) - '0';
    }
}
