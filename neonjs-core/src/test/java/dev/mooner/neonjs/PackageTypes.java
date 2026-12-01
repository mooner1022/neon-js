package dev.mooner.neonjs;

/** A public class whose methods name a type of its package only: generated code elsewhere cannot name that type. */
public class PackageTypes {
    static class Hidden {
    }

    public boolean hidden(Hidden h) {
        return h == null;
    }

    public Hidden make() {
        return new Hidden();
    }
}
