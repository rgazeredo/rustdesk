package com.carriez.flutter_hbb;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * Autonomous certificate renewal scheduler for AZSign remote access.
 * Manages background renewal lifecycle:
 * - Checks certificate expiration (fail-closed if expired / offline beyond validity).
 * - Schedules renewal at 75% of lifetime (e.g. 18h for 24h cert).
 * - Executes autonomous renewal with proof of local private key possession (reusing existing key).
 * - Performs atomic persistence of active.json without key rotation.
 * - Handles transient network failures with exponential backoff and randomized jitter.
 * - Stops immediately and fails closed upon revocation.
 * - Supports clean lifecycle cancellation.
 */
public final class AzsignRenewalScheduler {
    public interface Clock { long now(); }
    private final Clock clock;
    private volatile String lastFailure = "";
    private static final long CLOCK_RECHECK_MS = 60_000L;

    public enum State {
        IDLE,
        SCHEDULED,
        RENEWING,
        RENEWED,
        FAILED_RETRYING,
        REVOKED,
        EXPIRED,
        REENROLLMENT_REQUIRED,
        STOPPED
    }

    public static class RevokedException extends Exception {
        public RevokedException(String message) { super(message); }
    }

    public static class BlockedException extends Exception {
        public BlockedException(String message) { super(message); }
    }

    public static class ReenrollmentException extends Exception {
        public ReenrollmentException(String message) { super(message); }
    }

    public interface RenewalTransport {
        default void cancel() {}
        /**
         * Requests a single-use renewal challenge from CMS for the identity.
         */
        String requestChallenge(String identityId) throws Exception;

        /**
         * Submits CSR and challenge proof to CMS.
         * Returns renewed certificate (DER), CA certificate (DER), and updated profile (JSON).
         * Revocation is permanent; temporary blocks MUST NOT be mapped to revocation.
         * Throw BlockedException for a temporary block (preserve enrollment and retry).
         */
        RenewalPayload submitRenewal(String identityId, byte[] csrDer, String challenge, String challengeProof) throws Exception;
    }

    public static final class RenewalPayload {
        public final byte[] certificate;
        public final byte[] ca;
        public final JSONObject profile;

        public RenewalPayload(byte[] certificate, byte[] ca, JSONObject profile) {
            this.certificate = certificate;
            this.ca = ca;
            this.profile = profile;
        }
    }

    private final File directory;
    private final AzsignAccessIdentity identity;
    private final RenewalTransport transport;
    private final ScheduledExecutorService executor;
    private final Random random;

    private final AtomicReference<State> state = new AtomicReference<>(State.IDLE);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledFuture<?> scheduledTask = null;
    private long generation = 0;
    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    private long baseRetryDelayMs = 60_000L; // 1 minute
    private long maxRetryDelayMs = 3_600_000L; // 1 hour
    private int consecutiveFailures = 0;
    private long nextScheduledAttemptMs = 0L;

    public AzsignRenewalScheduler(File directory, RenewalTransport transport) {
        this(directory, transport, Executors.newSingleThreadScheduledExecutor());
    }

    public AzsignRenewalScheduler(File directory, RenewalTransport transport, ScheduledExecutorService executor) {
        this(directory, transport, executor, System::currentTimeMillis);
    }

    public AzsignRenewalScheduler(File directory, RenewalTransport transport, ScheduledExecutorService executor, Clock clock) {
        this.directory = directory;
        this.clock = clock;
        this.identity = new AzsignAccessIdentity(directory);
        this.transport = transport;
        this.executor = executor;
        this.random = new Random();
    }

    public void setRetryDelays(long baseMs, long maxMs) {
        this.baseRetryDelayMs = baseMs;
        this.maxRetryDelayMs = maxMs;
    }

    public synchronized void start() {
        if (running.getAndSet(true)) return;
        evaluateAndSchedule();
    }

    public synchronized void stop() {
        generation++;
        running.set(false);
        if (scheduledTask != null) {
            scheduledTask.cancel(true);
            scheduledTask = null;
        }
        transport.cancel();
        if (state.get() != State.REVOKED && state.get() != State.REENROLLMENT_REQUIRED) {
            state.set(State.STOPPED);
        }
    }

    public void close() {
        stop();
        executor.shutdownNow();
    }

    public State getState() {
        return state.get();
    }

    public long getNextScheduledAttemptMs() {
        return nextScheduledAttemptMs;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    public String getLastFailure() { return lastFailure; }

    /**
     * Determines whether remote transport is authorized based on active enrollment validity.
     * Returns false if certificate is missing, expired, or device is revoked.
     */
    public boolean isRemoteTransportAuthorized() {
        if (state.get() == State.REVOKED) return false;
        try {
            File activeFile = new File(directory, "active.json");
            if (!activeFile.exists()) return false;
            byte[] bytes = AzsignAccessIdentity.readLimited(activeFile, 32768);
            JSONObject active = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            byte[] certDer = Base64.getDecoder().decode(active.getString("certificate_base64"));
            X509Certificate cert = parseCertificate(certDer);
            cert.checkValidity();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Inspects active.json and calculates schedule delay until renewal window.
     * Default policy: renew at 75% of certificate lifetime, or immediately if past window.
     */
    public synchronized void evaluateAndSchedule() {
        if (!running.get()) return;

        try {
            File activeFile = new File(directory, "active.json");
            if (!activeFile.exists()) {
                state.set(State.IDLE);
                return;
            }

            byte[] bytes = AzsignAccessIdentity.readLimited(activeFile, 32768);
            JSONObject active = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            byte[] certDer = Base64.getDecoder().decode(active.getString("certificate_base64"));
            X509Certificate cert = parseCertificate(certDer);

            long now = clock.now();
            long notBefore = cert.getNotBefore().getTime();
            long notAfter = cert.getNotAfter().getTime();

            if (now >= notAfter) {
                state.set(State.EXPIRED);
                // Expired: attempt renewal immediately, but remote transport remains disabled until renewed
                scheduleExecution(0);
                return;
            }

            long totalLifetime = Math.max(1, notAfter - notBefore);
            long renewalTarget = notBefore + (long) (totalLifetime * 0.75); // 75% mark
            long delay = Math.max(0, renewalTarget - now);

            state.set(State.SCHEDULED);
            // TV boxes may boot with an old wall clock, then jump forward after
            // NTP. Executor delays use monotonic time: never sleep until a date
            // computed from that stale clock without rechecking it.
            if (delay > CLOCK_RECHECK_MS) {
                if (scheduledTask != null) scheduledTask.cancel(false);
                nextScheduledAttemptMs = now + CLOCK_RECHECK_MS;
                scheduledTask = executor.schedule(this::evaluateAndSchedule, CLOCK_RECHECK_MS, TimeUnit.MILLISECONDS);
            } else {
                scheduleExecution(delay);
            }
        } catch (Exception e) {
            lastFailure = e.getClass().getSimpleName();
            state.set(State.FAILED_RETRYING);
            scheduleRetry();
        }
    }

    private synchronized void scheduleExecution(long delayMs) {
        if (!running.get()) return;
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
        }
        nextScheduledAttemptMs = clock.now() + delayMs;
        scheduledTask = executor.schedule(this::runRenewalCycle, delayMs, TimeUnit.MILLISECONDS);
    }

    private synchronized void scheduleRetry() {
        if (!running.get() || state.get() == State.REVOKED) return;

        consecutiveFailures++;
        long backoff = baseRetryDelayMs * (1L << Math.min(consecutiveFailures - 1, 10));
        long boundedBackoff = Math.min(backoff, maxRetryDelayMs);

        // Apply ±20% randomized jitter
        double jitterFactor = 0.8 + (random.nextDouble() * 0.4);
        long delayWithJitter = Math.max(100L, (long) (boundedBackoff * jitterFactor));

        state.set(State.FAILED_RETRYING);
        scheduleExecution(delayWithJitter);
    }

    /**
     * Executes the renewal process:
     * 1. Reads current active enrollment and identity ID.
     * 2. Requests challenge from CMS.
     * 3. Generates CSR from local key (preserving key.der).
     * 4. Submits renewal request to CMS.
     * 5. Validates returned certificate with local identity and CA.
     * 6. Commits new active.json atomically.
     */
    public boolean performRenewalNow() throws Exception {
        if (!inFlight.compareAndSet(false, true)) throw new IOException("Renewal already in progress");
        try {
            return renew();
        } finally { inFlight.set(false); }
    }

    private boolean renew() throws Exception {
        final long attempt;
        synchronized (this) { attempt = generation; }
        state.set(State.RENEWING);

        File activeFile = new File(directory, "active.json");
        if (!activeFile.exists()) throw new FileNotFoundException("active.json not found");
        byte[] bytes = AzsignAccessIdentity.readLimited(activeFile, 32768);
        JSONObject active = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        String identityId = active.getString("identity_id");

        // 1. Challenge
        String challenge = transport.requestChallenge(identityId);

        // 2. CSR generated from existing key
        byte[] csrDer = identity.prepare(identityId);

        // 3. Submit renewal
        String proof = identity.signRenewal(identityId, challenge, csrDer);
        RenewalPayload payload = transport.submitRenewal(identityId, csrDer, challenge, proof);

        // 4. Verify certificate strictly against identity and CA
        byte[] enrolledCa = Base64.getDecoder().decode(active.getString("ca_base64"));
        if (!java.security.MessageDigest.isEqual(enrolledCa, payload.ca)
                && !isProductionReissue(active.optString("renewal_origin"), enrolledCa, payload.ca)) {
            throw new SecurityException("Renewal cannot replace the enrolled authority");
        }
        JSONObject enrolledProfile = active.getJSONObject("profile");
        boolean sameProfile = enrolledProfile.length() == 5 && payload.profile.length() == 5;
        for (String field : new String[]{"host", "server_name", "registration", "rendezvous", "relay"}) {
            sameProfile &= enrolledProfile.get(field).equals(payload.profile.get(field));
        }
        if (!sameProfile) {
            throw new SecurityException("Renewal cannot replace the enrolled gateway profile");
        }
        X509Certificate renewedLeaf = identity.verifyCertificate(identityId, payload.certificate, payload.ca);
        byte[] previousCertificate = Base64.getDecoder().decode(active.getString("certificate_base64"));
        X509Certificate previousLeaf = parseCertificate(previousCertificate);
        if (java.security.MessageDigest.isEqual(previousCertificate, payload.certificate)) {
            synchronized (this) {
                if (attempt != generation || Thread.currentThread().isInterrupted()
                    || !java.util.Arrays.equals(bytes, AzsignAccessIdentity.readLimited(activeFile, 32768))) {
                    throw new InterruptedIOException("Enrollment changed during renewal");
                }
                consecutiveFailures = 0;
                state.set(State.SCHEDULED);
                return false; // CMS may return the current certificate before its renewal window.
            }
        }
        if (!renewedLeaf.getNotAfter().after(previousLeaf.getNotAfter())) {
            throw new SecurityException("Renewal must extend certificate validity");
        }

        // 5. Atomic persist
        JSONObject newActive = new JSONObject(active.toString());
        newActive.put("identity_id", identityId);
        newActive.put("profile", payload.profile);
        newActive.put("certificate_base64", Base64.getEncoder().encodeToString(payload.certificate));
        newActive.put("ca_base64", Base64.getEncoder().encodeToString(payload.ca));
        newActive.put("expires_at", renewedLeaf.getNotAfter().getTime());

        synchronized (this) {
            if (attempt != generation || Thread.currentThread().isInterrupted()
                || !java.util.Arrays.equals(bytes, AzsignAccessIdentity.readLimited(activeFile, 32768))) {
                throw new InterruptedIOException("Enrollment changed during renewal");
            }
            writeAtomic(activeFile, newActive.toString().getBytes(StandardCharsets.UTF_8));
            consecutiveFailures = 0;
            state.set(State.RENEWED);
        }
        return true;
    }

    public synchronized void handleRevoked() {
        state.set(State.REVOKED);
        File activeFile = new File(directory, "active.json");
        if (activeFile.exists()) activeFile.delete();
        stop();
    }

    public void runRenewalCycle() {
        final long attempt;
        synchronized (this) {
            if (!running.get()) return;
            attempt = generation;
        }

        try {
            boolean changed = performRenewalNow();
            lastFailure = "";
            // Reschedule next regular renewal based on the new certificate
            if (changed) evaluateAndSchedule();
            else scheduleExecution(60_000L); // Clock skew must not create a busy renewal loop.
        } catch (RevokedException revoked) {
            synchronized (this) { if (attempt == generation) handleRevoked(); }
        } catch (ReenrollmentException required) {
            synchronized (this) {
                if (attempt == generation) {
                    state.set(State.REENROLLMENT_REQUIRED);
                    stop();
                }
            }
        } catch (Exception error) {
            lastFailure = error.getClass().getSimpleName();
            scheduleRetry();
        }
    }

    // Only the public production trust anchor is bundled. Never accept a root from the wire.
    private static final String PRODUCTION_ROOT = "MIIFcDCCA1igAwIBAgIUIhTqaqAigBTB9ZBABihvfxXAnfowDQYJKoZIhvcNAQELBQAwPjEPMA0GA1UECgwGQVpTaWduMSswKQYDVQQDDCJBWlNpZ24gUnVzdERlc2sgUGlsb3QgUm9vdCBDQSAyMDI2MB4XDTI2MDkyNjExMzA1NVoXDTM2MDkyMzExMzA1NVowPjEPMA0GA1UECgwGQVpTaWduMSswKQYDVQQDDCJBWlNpZ24gUnVzdERlc2sgUGlsb3QgUm9vdCBDQSAyMDI2MIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAvXcX410JeZYWqdlxcl5kAQQ6CzqGItFCxQzncTCcfZalgZTp9u/pHEUijmrDCwAez+QczlWMh9NfuUORTWJ0u5gh51ucMxgYT2GUWB3tkG0LgvSSbjSqOjspym/4HG4IZeixWq9eFFeJJqHtCBQymkJHg9uc+Yq+JRiI/xcgr3JcmyI/8nkfHbKCKlx7NzkANM6CCyFAj5D4s1IY3lVga1xq7qvCr4cYVdJPj50uacxG64QxESLvA9ie023KR87r4I9tRWYz2Nrx9Bs3vow0xlCIaunCCWFRn64OAV/v5sxh8/HCBQ8SEMya2uRYzjaJGDSi6ghxYyPNETGoVU0fQxRZAZ6D71lpKZXOT+7PLnq5qiCdqbu4mwbQ3l71lV+0mSltJCpolieI66Fb0oHCn1x/XYD2YYSXPAWPVYQvPeYuAGBqOGog0NxNpFDAFgootDd0nIVPWBOV3Riq2Owwputf0FsCMygbdXfsAgy0XeNVzyg53ERCPmTd2A4lbB1Ej1KIImKrRY42kWX5WbN2IQBLLwkpywu7xzk+Sp8VuW2bnNoV02JzdYCYLGm47kKtBuHY8BAY4k9XggC73UzwZHoYBOKOaJ2uZLuxznAFMyeAv6niBIfPuqALEmqLEWNionm8EtnuSJutaeewGiWes6ZLcCtVZDUSiZ6ui8ox6xcCAwEAAaNmMGQwHwYDVR0jBBgwFoAUE+Syql0/aCS0cnNieHC59E2Db1kwEgYDVR0TAQH/BAgwBgEB/wIBATAOBgNVHQ8BAf8EBAMCAQYwHQYDVR0OBBYEFBPksqpdP2gktHJzYnhwufRNg29ZMA0GCSqGSIb3DQEBCwUAA4ICAQA1m/Tb9wkmX7HznMwI4DdYftFyoIAYj5Q1Gn1G0rfrglz9qJDtOBc7YgjuHsrT6jGcewZhw9c+8uyxdIULodZyJi1VMS880/TWiRbKItn/Qdno5IVL690ra4/ouSrdcT7CEJbwn2QN+btQ/oJ/QPUXbXKqZzTpxedLIgm/HZ6B4OiRRTdrY1YaJ6e/8wDuKoUji1LZvDVJHQ4CpYA4VdHn4OkwpDHpZgwNc08tiVafHqnVmHlid5wzFDKUafeBVcdYjokQWx48Isyq4UMKIrobuJQ9H7SlEWdv6YS8hwfDRhmF+Mf+WcgA9Y/7izhwpGv/dCpNUB/kUrBqbBK6rLjrY+v2B7Z5BPIY+IhWyHdyZjorLX3kSH+eOt2L6a1p2K4pS6d9MLxieWG2hac00v4M+J4z4zQ0RVe9P1yFI+4nmqDTNJwT5Y2v36w+pWcGFwPZQcgTiK4sH3QfW4C12oMSRD9cXL+Bbp36D+0GLEVrrpzGa49Q0fe0RApq6AL+8sqCZHOWcHgXAwWJwHHeUSxYyJixCmjZfe4lAFzpyUyoltlz8ow0pqHav67w1MaXKiwm2nqF1SwDbk9Fp2W6GDJ/rYXjffagoZIgwaQqlDRjQENUm+7aqznnPp3jUTJzjUCeFY43ZbGT/wdUN5MP9+TxTtg0+/dHaql73WG2UhMqsg==";

    private static boolean isProductionReissue(String origin, byte[] previous, byte[] next) throws Exception {
        if (!"https://app.azsign.com.br".equals(origin)) return false;
        try {
            return validateProductionChain(previous, next);
        } catch (java.security.GeneralSecurityException invalidChain) {
            throw new SecurityException("Invalid replacement authority", invalidChain);
        }
    }

    private static boolean validateProductionChain(byte[] previous, byte[] next) throws Exception {
        X509Certificate root = parseCertificate(Base64.getDecoder().decode(PRODUCTION_ROOT));
        X509Certificate oldCa = parseCertificate(previous);
        X509Certificate newCa = parseCertificate(next);
        root.checkValidity();
        newCa.checkValidity();
        // A previously enrolled CA may have expired while the device was offline.
        oldCa.verify(root.getPublicKey());
        if (!java.util.Arrays.equals(oldCa.getEncoded(), previous)
                || !java.util.Arrays.equals(newCa.getEncoded(), next)
                || !oldCa.getIssuerX500Principal().equals(root.getSubjectX500Principal())
                || !newCa.getIssuerX500Principal().equals(root.getSubjectX500Principal())
                || !oldCa.getSubjectX500Principal().equals(newCa.getSubjectX500Principal())
                || oldCa.getBasicConstraints() != 0 || newCa.getBasicConstraints() != 0
                || newCa.getKeyUsage() == null || !newCa.getKeyUsage()[5]
                || newCa.getNotBefore().before(oldCa.getNotBefore())
                || !newCa.getNotAfter().after(oldCa.getNotAfter())
                || newCa.getNotAfter().after(root.getNotAfter())) return false;

        java.security.cert.PKIXParameters params = new java.security.cert.PKIXParameters(
            java.util.Collections.singleton(new java.security.cert.TrustAnchor(root, null)));
        // Private offline root; no public CRL/OCSP endpoints. CMS enforces device revocation.
        params.setRevocationEnabled(false);
        java.security.cert.CertPath path = CertificateFactory.getInstance("X.509")
            .generateCertPath(java.util.Collections.singletonList(newCa));
        java.security.cert.CertPathValidator.getInstance("PKIX").validate(path, params);
        return true;
    }

    private static X509Certificate parseCertificate(byte[] der) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der));
    }

    public static void writeAtomic(File target, byte[] bytes) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory: " + parent);
        }
        File temp = new File(parent, target.getName() + ".tmp." + System.nanoTime());
        try {
            AzsignAccessIdentity.writePrivate(temp, bytes);
            if (!temp.renameTo(target)) throw new IOException("Failed to atomically commit file: " + target);
        } finally { if (temp.exists()) temp.delete(); }
    }
}
