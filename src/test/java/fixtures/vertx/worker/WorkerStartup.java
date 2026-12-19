// SPDX-License-Identifier: Apache-2.0
package fixtures.vertx.worker;

import com.guicedee.vertx.spi.VerticleStartup;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;

import java.util.function.Consumer;

public class WorkerStartup implements VerticleStartup<WorkerStartup> {
    public static volatile Consumer<Invocation> onStart;

    @Override
    public void start(Promise<Void> ready, Vertx vertx, AbstractVerticle verticle, String assignedPackage) {
        var callback = onStart;
        if (callback == null) {
            ready.complete();
        } else {
            callback.accept(new Invocation(ready, assignedPackage, Context.isOnWorkerThread()));
        }
    }

    public record Invocation(Promise<Void> ready, String assignedPackage, boolean workerThread) {}
}
