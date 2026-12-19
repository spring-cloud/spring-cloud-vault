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

import java.util.Map;

import org.junit.jupiter.api.Test;

import org.springframework.boot.bootstrap.DefaultBootstrapContext;
import org.springframework.boot.context.config.ConfigData;
import org.springframework.boot.logging.DeferredLogs;
import org.springframework.cloud.vault.config.VaultAutoConfiguration.TaskSchedulerWrapper;
import org.springframework.cloud.vault.util.IntegrationTestSupport;
import org.springframework.core.env.PropertySource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.util.PropertyTransformer;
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

		DefaultBootstrapContext context = bootstrapContext();

		PropertySource<?> source = loadSource(context, RequestedSecret.rotating("secret/sample"), "one.");

		assertThat(loadSource(context, RequestedSecret.rotating("secret/sample"), "one.")).isSameAs(source);
		PropertySource<?> renamed = loadSource(context, RequestedSecret.rotating("secret/sample"), "two.");
		assertThat(renamed).isNotSameAs(source);
		assertThat(loadSource(context, RequestedSecret.renewable("secret/sample"), "two.")).isNotSameAs(renamed);
	}

	@Test
	public void shouldDistinguishDefaultAndContextualKeyValueTransformations() {

		DefaultBootstrapContext context = bootstrapContext();
		PropertySource<?> source = loadSource(context, KeyValueSecretBackendMetadata.create("secret", "sample"));

		assertThat(loadSource(context, KeyValueSecretBackendMetadata.create("secret", "sample"))).isSameAs(source);
		assertThat(loadSource(context, KeyValueSecretBackendMetadata.create("secret/sample"))).isNotSameAs(source);
	}

	@Test
	public void shouldDistinguishCustomTransformers() {

		DefaultBootstrapContext context = bootstrapContext();
		PropertyTransformer transformer = renameTo("first");
		PropertySource<?> source = loadSource(context,
				KeyValueSecretBackendMetadata.create("secret/sample", transformer));

		assertThat(loadSource(context, KeyValueSecretBackendMetadata.create("secret/sample", transformer)))
			.isSameAs(source);
		assertThat(loadSource(context, KeyValueSecretBackendMetadata.create("secret/sample", renameTo("second"))))
			.isNotSameAs(source);
	}

	@Test
	public void shouldRespectUnregistrationInCustomLeaseContainer() {

		DefaultBootstrapContext context = bootstrapContext();
		SecretLeaseContainer container = new SecretLeaseContainer(context.get(VaultTemplate.class),
				context.get(TaskSchedulerWrapper.class).getTaskScheduler());
		context.register(SecretLeaseContainer.class, it -> container);
		RequestedSecret secret = RequestedSecret.rotating("secret/sample");

		loadSource(context, secret, "one.");
		assertThat(container.unregister(secret)).isTrue();
		loadSource(context, secret, "one.");
		assertThat(container.unregister(secret)).isTrue();
	}

	private PropertyTransformer renameTo(String key) {
		return input -> Map.of(key, input.get("value"));
	}

	private DefaultBootstrapContext bootstrapContext() {
		DefaultBootstrapContext context = new DefaultBootstrapContext();
		VaultProperties properties = new VaultProperties();
		properties.setAuthentication(VaultProperties.AuthenticationMethod.NONE);
		context.register(VaultProperties.class, it -> properties);
		context.register(VaultTemplate.class, it -> mock(VaultTemplate.class));
		context.register(TaskSchedulerWrapper.class,
				it -> new TaskSchedulerWrapper(mock(ThreadPoolTaskScheduler.class)));
		return context;
	}

	private PropertySource<?> loadSource(DefaultBootstrapContext context, RequestedSecret secret, String prefix) {

		DefaultSecretBackendConfigurer configurer = new DefaultSecretBackendConfigurer();
		configurer.add(secret, PropertyTransformers.propertyNamePrefix(prefix));
		return loadSource(context, configurer.getSecretBackends().get(0));
	}

	private PropertySource<?> loadSource(DefaultBootstrapContext context, SecretBackendMetadata backend) {
		VaultConfigDataLoader loader = new VaultConfigDataLoader(new DeferredLogs());
		return loader.load(() -> context, new VaultConfigLocation(backend, false)).getPropertySources().get(0);
	}

}
