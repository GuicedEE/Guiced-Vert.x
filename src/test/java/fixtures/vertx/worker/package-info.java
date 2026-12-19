// SPDX-License-Identifier: Apache-2.0
@com.guicedee.vertx.spi.Verticle(value = "coverage-child", threadingModel = io.vertx.core.ThreadingModel.WORKER,
        workerPoolSize = 2, capabilities = com.guicedee.vertx.spi.Verticle.Capabilities.Web)
package fixtures.vertx.worker;
