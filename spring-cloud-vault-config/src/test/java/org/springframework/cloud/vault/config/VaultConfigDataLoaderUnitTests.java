/*
 * Copyright 2020-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.springframework.cloud.vault.config;

import org.junit.jupiter.api.Test;

import org.springframework.boot.bootstrap.DefaultBootstrapContext;
import org.springframework.boot.context.config.ConfigData;
import org.springframework.boot.logging.DeferredLogs;
import org.springframework.cloud.vault.util.IntegrationTestSupport;
import org.springframework.core.env.PropertySource;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.util.PropertyTransformers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Unit tests for {@link VaultConfigDataLoader}.
 *
 * @author Mark Paluch
 * @author iyuzhang
 */
public class VaultConfigDataLoaderUnitTests extends IntegrationTestSupport {

	@Test
	public void shouldConsiderDisabledVault() {

		VaultConfigDataLoader loader = new VaultConfigDataLoader(new DeferredLogs());
		DefaultBootstrapContext context = new DefaultBootstrapContext();

		VaultProperties properties = new VaultProperties();
		properties.setEnabled(false);

		context.register(VaultProperties.class, it -> properties);

		ConfigData vaultDisabled = loader.load(() -> context, new VaultConfigLocation("foo", true));

		assertThat(vaultDisabled).isNull();
	}

	@Test
	public void shouldOnlyReuseLeasedSourcesForMatchingPrefixesAndLeaseModes() {

		DefaultBootstrapContext context = new DefaultBootstrapContext();
		context.register(VaultProperties.class, it -> new VaultProperties());
		context.register(SecretLeaseContainer.class, it -> mock(SecretLeaseContainer.class));

		PropertySource<?> source = loadSource(context, RequestedSecret.rotating("secret/sample"), "one.");

		assertThat(loadSource(context, RequestedSecret.rotating("secret/sample"), "one.")).isSameAs(source);
		assertThat(loadSource(context, RequestedSecret.rotating("secret/sample"), "two.")).isNotSameAs(source);
		assertThat(loadSource(context, RequestedSecret.renewable("secret/sample"), "one.")).isNotSameAs(source);
	}

	private PropertySource<?> loadSource(DefaultBootstrapContext context, RequestedSecret secret, String prefix) {

		DefaultSecretBackendConfigurer configurer = new DefaultSecretBackendConfigurer();
		configurer.add(secret, PropertyTransformers.propertyNamePrefix(prefix));
		VaultConfigLocation location = new VaultConfigLocation(configurer.getSecretBackends().get(0), false);
		VaultConfigDataLoader loader = new VaultConfigDataLoader(new DeferredLogs());
		return loader.load(() -> context, location).getPropertySources().get(0);
	}

}
