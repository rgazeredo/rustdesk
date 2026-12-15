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

    // One-way reissue only. Both exact DER fingerprints were verified against
    // the production root. A server response cannot add a new trusted key.
    private static boolean isProductionReissue(String origin, byte[] previous, byte[] next) throws Exception {
        if (!"https://app.azsign.com.br".equals(origin)) return false;
        java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
        if (!"zCASAIkUoBMRrS2Fk1zl/JTxGQ90TtK72K7lbGNzSY0=".equals(Base64.getEncoder().encodeToString(sha.digest(previous)))
                || !"+pIsd4aOp9j9ch+UBgbuo0/YtRYNojALj3fX41bKDNg=".equals(Base64.getEncoder().encodeToString(sha.digest(next)))) return false;
        X509Certificate oldCa = parseCertificate(previous);
        X509Certificate newCa = parseCertificate(next);
        newCa.checkValidity();
        return oldCa.getSubjectX500Principal().equals(newCa.getSubjectX500Principal())
            && oldCa.getIssuerX500Principal().equals(newCa.getIssuerX500Principal())
            && java.security.MessageDigest.isEqual(oldCa.getPublicKey().getEncoded(), newCa.getPublicKey().getEncoded())
            && newCa.getNotAfter().after(oldCa.getNotAfter());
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
