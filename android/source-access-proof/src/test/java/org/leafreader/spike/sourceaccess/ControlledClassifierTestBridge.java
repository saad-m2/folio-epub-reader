package org.leafreader.spike.sourceaccess;

/**
 * Test-only bridge that exposes the package-private controlled test classifier factory without
 * widening {@link AccessClassifier#forControlledTestProvider()}.
 */
public final class ControlledClassifierTestBridge {

    private ControlledClassifierTestBridge() {
    }

    public static AccessClassifier controlledClassifier() {
        return AccessClassifier.forControlledTestProvider();
    }
}