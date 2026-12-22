package forge.agent;

import forge.util.BuildInfo;

/** The Forge build on the classpath and this bridge's own version, for the ready lines, the status and the chat. */
final class Versions {

    private Versions() {
    }

    /** Forge's version from its jar, as its Help menu shows it: {@code 2.0.17-SNAPSHOT-12.18} for a daily snapshot. */
    static String forge() {
        return BuildInfo.getVersionString();
    }

    /** This jar's version from its manifest, or {@code dev} when it runs from a classes folder. */
    static String bridge() {
        final String version = Versions.class.getPackage().getImplementationVersion();
        return version == null || version.isEmpty() ? "dev" : version;
    }
}
