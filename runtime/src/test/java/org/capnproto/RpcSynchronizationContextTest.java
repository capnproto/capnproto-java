package org.capnproto;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Runs the same checks as the dependency-free command-line test runner. */
public class RpcSynchronizationContextTest {
    @TestFactory
    Stream<DynamicTest> synchronizationContext() {
        return RpcSynchronizationContextChecks.all().stream()
                .map(check -> DynamicTest.dynamicTest(check.name, check.action::run));
    }
}
