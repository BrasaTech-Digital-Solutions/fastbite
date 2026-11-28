package es.brasatech.fastbite.application.office;

import java.time.Instant;
import java.util.Optional;

public interface OwnerEmailPort {
    record Status(String id, String email, String pendingEmail, boolean verified) { }
    record OwnerContact(String username, String fullName, String email, Instant emailVerifiedAt, String language) { }
    Optional<Status> status(String username);
    default Optional<OwnerContact> findContactById(String userId) { return Optional.empty(); }
    default Optional<OwnerContact> findContactByUsername(String username) { return Optional.empty(); }
    boolean request(String username, String email, String language, Instant now);
    boolean resend(String username, Instant now);
    Optional<String> verify(String hash, Instant now);
}
