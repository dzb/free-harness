package com.jujin.harness.app;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowDriverDefault;
import com.jujin.freeway.flow.FlowEngine;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.flow.GraphSpec;
import com.jujin.freeway.flow.TaskHandler;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The {@code @name} wiring contract: a contributed {@code "default"} driver
 * must resolve handlers through container bindings. A driver built with a
 * null container fails every task lookup at first eval — this test builds
 * the same shape DataModule uses (deferred factory + real container) over a
 * tiny v3 graph, with no LLM involved.
 */
class DiagnosisGraphWiringTest {

    @Test
    void contributedDriverResolvesAtNameThroughContainerBindings() {
        var ran = new AtomicBoolean(false);
        String json = """
            {"id":"t","title":"t","version":3,"entry":"start",
             "nodes":[{"id":"start","type":"start"},
                      {"id":"go","type":"activity","task":"@tiny:ping"},
                      {"id":"end","type":"end"}],
             "links":[{"from":"start","to":"go"},{"from":"go","to":"end"}]}""";
        try (Container c = Freeway.create(
                binder -> {
                    binder.contribute(FlowDriver.class).addDeferred("default",
                        cc -> new FlowDriverDefault(cc,
                            Executors.newVirtualThreadPerTaskExecutor()));
                    binder.bind(TaskHandler.class)
                        .to(cc -> (ctx, node) -> ran.set(true))
                        .id("tiny:ping");
                },
                new FlowModule())) {
            FlowEngine engine = c.get(FlowEngine.class);
            engine.load(GraphSpec.fromText(json).create());
            engine.run("t", FlowContext.of());
            assertTrue(ran.get(),
                "the contributed driver must resolve @tiny:ping via the container binding");
        }
    }
}
