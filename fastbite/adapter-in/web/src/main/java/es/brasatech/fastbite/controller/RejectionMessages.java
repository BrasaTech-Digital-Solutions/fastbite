package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.domain.exception.LocalizedRejection;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;

import java.util.Arrays;
import java.util.Locale;

/** Render localized domain rejections in form errors, retaining the English fallback. */
final class RejectionMessages {
    private RejectionMessages() { }

    static String resolve(Exception rejection, MessageSource messages) {
        if (rejection instanceof LocalizedRejection localized)
            return resolve(localized, messages, LocaleContextHolder.getLocale());
        return rejection.getMessage();
    }

    /** The message in the user's language; a country given as a {@link Locale} is named in that language too. */
    static String resolve(LocalizedRejection rejection, MessageSource messages, Locale locale) {
        Object[] args = Arrays.stream(rejection.args())
                .map(arg -> arg instanceof Locale country ? countryName(country, locale) : arg)
                .toArray();
        return messages.getMessage(rejection.key(), args, rejection.getMessage(), locale);
    }

    private static String countryName(Locale country, Locale locale) {
        String name = country.getDisplayCountry(locale);
        return name.isBlank() ? country.getCountry() : name;
    }
}
