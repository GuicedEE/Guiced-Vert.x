// SPDX-License-Identifier: Apache-2.0
package fixtures.vertx;

import com.guicedee.vertx.auth.AuthKeyStore;
import com.guicedee.vertx.auth.AuthOptions;
import com.guicedee.vertx.auth.AuthPubSecKey;
import com.guicedee.vertx.auth.properties.PropertyFileAuthOptions;

@AuthOptions(keyStore = @AuthKeyStore(path = "src/test/resources/test-keystore.jceks", type = "jceks"),
        pubSecKeys = {
                @AuthPubSecKey(algorithm = "HS256", buffer = "first-fixture-key"),
                @AuthPubSecKey(algorithm = "HS512", buffer = "second-fixture-key")
        })
@PropertyFileAuthOptions(path = "src/test/resources/test-auth.properties")
public final class AuthConfiguration {}
