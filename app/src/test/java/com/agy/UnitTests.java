package com.agy;

/**
 * Pure JVM unit test entry point dispatching cohesive domain test suites.
 */
public final class UnitTests {

    private UnitTests() {
    }

    public static void main(String[] args) throws Exception {
        UiAndGatewayTests.runAll();
        SecurityAndStorageTests.runAll();
        CoreRuntimeTests.runAll();
        CoreLifecycleTests.runAll();
        IslandIntegrationTests.runAll();
        System.out.println("[OK] Java unit tests passed (" + TestSupport.passed() + " checks).");
    }
}
