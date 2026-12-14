package dash.rotation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Guided rotation of the bridge secret of one linked server: generate, write on both sides, test the link with the new
 * secret, and put the old secret back when the test fails (then test again). Pure logic over {@link FleetRotationBackend};
 * reports fingerprints only, never a secret. Platform free.
 */
public final class FleetRotation {

    public record Step(String name, boolean ok, String detail) {
    }

    /**
     * {@code changed}: the stored secret is not the old one any more at the end. {@code rolledBack}: the old secret was put
     * back and verified.
     */
    public record Outcome(boolean success, boolean changed, boolean rolledBack, String headline, String oldFingerprint,
            String newFingerprint, List<Step> steps) {
    }

    private final FleetRotationBackend backend;
    private final Supplier<String> generator;
    private final BooleanSupplier forceTestFailure;

    public FleetRotation(FleetRotationBackend backend, Supplier<String> generator, BooleanSupplier forceTestFailure) {
        this.backend = backend;
        this.generator = generator;
        this.forceTestFailure = forceTestFailure == null ? () -> false : forceTestFailure;
    }

    public Outcome rotate(long serverId) {
        List<Step> steps = new ArrayList<>();
        FleetRotationBackend.ServerRow row = backend.server(serverId);
        if (row == null) {
            return fail("This server does not exist any more.", "", "", steps);
        }
        String old = backend.currentSecret(serverId);
        String oldFp = SecretTools.fingerprint(old);
        if (!row.rotatable()) {
            return fail(row.note().isEmpty() ? "This server cannot be rotated from NeoDash." : row.note(), oldFp, "", steps);
        }
        if (!SecretTools.validSecret(old)) {
            return fail("This server has no usable bridge secret to rotate.", oldFp, "", steps);
        }
        String next = generator.get();
        if (!SecretTools.validSecret(next) || next.equals(old)) {
            return fail("A new secret could not be generated. Nothing was changed.", oldFp, "", steps);
        }
        String newFp = SecretTools.fingerprint(next);
        steps.add(new Step("Generate a new secret", true, "Fingerprint " + newFp));

        FleetRotationBackend.Applied applied = backend.apply(serverId, next);
        steps.add(new Step("Write the new secret on the server and in NeoDash", applied.ok(),
                applied.ok() ? "Mode: " + applied.mode() : applied.message()));
        if (!applied.ok()) {
            return fail("The new secret could not be written. Nothing was changed.", oldFp, newFp, steps);
        }

        FleetRotationBackend.Probe probe = backend.probe(serverId);
        boolean forced = forceTestFailure.getAsBoolean();
        boolean good = !forced && (probe == FleetRotationBackend.Probe.OK || probe == FleetRotationBackend.Probe.OFFLINE_AGREE);
        steps.add(new Step("Test the connection with the new secret", good, describe(probe, forced)));
        if (good) {
            return new Outcome(true, true, false, probe == FleetRotationBackend.Probe.OK
                    ? "The bridge secret was rotated and the connection works with the new secret."
                    : "The bridge secret was rotated. The server is stopped; its config and NeoDash carry the same new secret.",
                    oldFp, newFp, steps);
        }

        FleetRotationBackend.Applied back = backend.apply(serverId, old);
        steps.add(new Step("Roll back to the old secret", back.ok(), back.ok() ? "Mode: " + back.mode() : back.message()));
        if (!back.ok()) {
            return new Outcome(false, true, false,
                    "The test failed and the rollback did not work. Check this server by hand: the server and NeoDash may disagree.",
                    oldFp, newFp, steps);
        }
        FleetRotationBackend.Probe again = backend.probe(serverId);
        boolean restored = again == FleetRotationBackend.Probe.OK || again == FleetRotationBackend.Probe.OFFLINE_AGREE;
        steps.add(new Step("Test the connection with the old secret", restored, describe(again, false)));
        return new Outcome(false, !restored, restored,
                restored ? "The test failed, so the old secret was put back. Nothing changed."
                        : "The test failed and the old secret could not be confirmed after the rollback. Run the connection check.",
                oldFp, newFp, steps);
    }

    private static String describe(FleetRotationBackend.Probe probe, boolean forced) {
        if (forced) {
            return "Failure forced for testing.";
        }
        return switch (probe) {
            case OK -> "The bridge accepted NeoDash's secret.";
            case REJECTED -> "The bridge rejected the secret NeoDash stores.";
            case UNREACHABLE -> "The bridge did not answer.";
            case OFFLINE_AGREE -> "The server is stopped; config and NeoDash agree.";
            case OFFLINE_DIFFER -> "The server is stopped and its config holds a different secret.";
        };
    }

    private static Outcome fail(String headline, String oldFp, String newFp, List<Step> steps) {
        return new Outcome(false, false, false, headline, oldFp, newFp, steps);
    }
}
