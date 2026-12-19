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

import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.cloud.context.refresh.ContextRefresher;
import org.springframework.cloud.vault.util.IntegrationTestSupport;
import org.springframework.cloud.vault.util.Settings;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.vault.core.VaultKeyValueOperationsSupport;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.env.LeaseAwareVaultPropertySource;
import org.springframework.vault.core.lease.SecretLeaseContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Integration tests for {@link VaultConfigDataLoader}.
 *
 * @author Mark Paluch
 * @author iyuzhang
 */
public class VaultConfigDataLoaderIntegrationTests extends IntegrationTestSupport {

	@BeforeEach
	public void before() {

		VaultOperations operations = this.vaultRule.prepare().getVaultOperations();
		operations.write("secret/my-config-loader", Collections.singletonMap("default-key", "default"));

		operations.opsForKeyValue("versioned", VaultKeyValueOperationsSupport.KeyValueBackend.KV_2)
			.put("my-versioned-path", Collections.singletonMap("key", "versioned"));

		operations.write("secret/my-config-loader/cloud", Collections.singletonMap("default-key", "cloud"));
	}

	@Test
	public void shouldConsiderProfiles() {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.setAdditionalProfiles("cloud");

		try (ConfigurableApplicationContext context = application.run("--spring.application.name=my-config-loader",
				"--spring.config.import=vault:", "--spring.cloud.vault.token=" + Settings.token().getToken())) {

			assertThat(context.getEnvironment().getProperty("default-key")).isEqualTo("cloud");
		}
	}

	@Test
	public void shouldConsiderPrefix() {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.setAdditionalProfiles("cloud");

		try (ConfigurableApplicationContext context = application.run("--spring.application.name=my-config-loader",
				"--spring.config.import=vault:///versioned/my-versioned-path?prefix=example.",
				"--spring.cloud.vault.token=" + Settings.token().getToken())) {

			assertThat(context.getEnvironment().getProperty("example.key")).isEqualTo("versioned");
		}
	}

	@Test
	public void shouldReloadPropertiesWithoutLeaseManagement() {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);

		try (ConfigurableApplicationContext context = application.run(
				"--spring.config.import=vault:///secret/my-config-loader",
				"--spring.cloud.vault.token=" + Settings.token().getToken(),
				"--spring.cloud.vault.config.lifecycle.enabled=false")) {

			assertThat(context.getEnvironment().getProperty("default-key")).isEqualTo("default");
			prepare().getVaultOperations()
				.write("secret/my-config-loader", Collections.singletonMap("default-key", "updated"));
			context.getBean(ContextRefresher.class).refresh();
			assertThat(context.getEnvironment().getProperty("default-key")).isEqualTo("updated");
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	public void shouldRetainLeasedPropertiesAcrossRefresh(boolean failFast) {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);

		try (ConfigurableApplicationContext context = application.run(
				"--spring.config.import=vault:///versioned/my-versioned-path?prefix=example.",
				"--spring.cloud.vault.token=" + Settings.token().getToken(),
				"--spring.cloud.vault.fail-fast=" + failFast)) {

			ConfigurableEnvironment environment = context.getEnvironment();
			ContextRefresher refresher = context.getBean(ContextRefresher.class);
			LeaseAwareVaultPropertySource source = (LeaseAwareVaultPropertySource) environment.getPropertySources()
				.get("versioned/my-versioned-path");

			assertThat(environment.getProperty("example.key")).isEqualTo("versioned");
			assertThat(refresher.refresh()).doesNotContain("example.key");
			assertThat(environment.getPropertySources().get("versioned/my-versioned-path")).isSameAs(source);
			assertThat(environment.getProperty("example.key")).isEqualTo("versioned");

			prepare().getVaultOperations()
				.opsForKeyValue("versioned", VaultKeyValueOperationsSupport.KeyValueBackend.KV_2)
				.put("my-versioned-path", Collections.singletonMap("key", "rotated"));
			context.getBean(SecretLeaseContainer.class).rotate(source.getRequestedSecret());
			assertThat(environment.getProperty("example.key")).isEqualTo("rotated");
			assertThat(refresher.refresh()).doesNotContain("example.key");
			assertThat(environment.getProperty("example.key")).isEqualTo("rotated");
		}
	}

	@Test
	public void shouldRegisterAnExplicitlyUnregisteredSecretOnRefresh() {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);

		try (ConfigurableApplicationContext context = application.run(
				"--spring.config.import=vault:///secret/my-config-loader",
				"--spring.cloud.vault.token=" + Settings.token().getToken())) {

			ConfigurableEnvironment environment = context.getEnvironment();
			LeaseAwareVaultPropertySource source = (LeaseAwareVaultPropertySource) environment.getPropertySources()
				.get("secret/my-config-loader");
			SecretLeaseContainer container = context.getBean(SecretLeaseContainer.class);
			ContextRefresher refresher = context.getBean(ContextRefresher.class);
			VaultOperations operations = prepare().getVaultOperations();

			assertThat(container.unregister(source.getRequestedSecret())).isTrue();
			operations.write("secret/my-config-loader", Collections.singletonMap("default-key", "updated"));
			refresher.refresh();
			assertThat(environment.getProperty("default-key")).isEqualTo("updated");

			source = (LeaseAwareVaultPropertySource) environment.getPropertySources().get("secret/my-config-loader");
			assertThat(container.unregister(source.getRequestedSecret())).isTrue();
			operations.delete("secret/my-config-loader");
			refresher.refresh();
			assertThat(environment.getProperty("default-key")).isNull();
		}
	}

	@Test
	public void shouldUseTheCurrentPropertyMappingOnExplicitRotation() {

		AtomicReference<String> target = new AtomicReference<>("original.key");
		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.addBootstrapRegistryInitializer(
				registry -> registry.register(VaultConfigurer.class, bootstrap -> configurer -> {
					PropertyNameTransformer transformer = new PropertyNameTransformer();
					transformer.addKeyTransformation("default-key", target.get());
					configurer.add(KeyValueSecretBackendMetadata.create("secret/my-config-loader", transformer));
				}));

		try (ConfigurableApplicationContext context = application.run("--spring.config.import=vault://",
				"--spring.cloud.vault.token=" + Settings.token().getToken())) {

			ConfigurableEnvironment environment = context.getEnvironment();
			ContextRefresher refresher = context.getBean(ContextRefresher.class);
			assertThat(environment.getProperty("original.key")).isEqualTo("default");
			refresher.refresh();
			assertThat(environment.getProperty("original.key")).isEqualTo("default");

			target.set("renamed.key");
			refresher.refresh();
			assertThat(environment.getProperty("original.key")).isNull();

			rotateSecret(context, "rotated");
			assertThat(environment.getProperty("original.key")).isNull();
			assertThat(environment.getProperty("renamed.key")).isEqualTo("rotated");

			target.set("original.key");
			refresher.refresh();
			assertThat(environment.getProperty("original.key")).isNotEqualTo("default");
			rotateSecret(context, "latest");
			assertThat(environment.getProperty("original.key")).isEqualTo("latest");
			assertThat(environment.getProperty("renamed.key")).isNull();
		}
	}

	@Test
	public void shouldConsiderNoAuthentication() {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);

		try (ConfigurableApplicationContext context = application.run("--spring.application.name=my-config-loader",
				"--spring.config.import=vault:", "--spring.cloud.vault.authentication=NONE")) {

			// while the Vault startup leads to Status 403 Forbidden [secret/application],
			// we expect that the application can still boot up.
			assertThat(context).isNotNull();
		}
	}

	@Test
	public void vaultLocationEndingWithSlashShouldFail() {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);
		application.setAdditionalProfiles("cloud");

		try (ConfigurableApplicationContext context = application.run("--spring.application.name=my-config-loader",
				"--spring.config.import=vault://secret/my-config-loader/cloud/",
				"--spring.cloud.vault.token=" + Settings.token().getToken())) {

			fail("expected exception");
		}
		catch (IllegalArgumentException e) {
			assertThat(e).hasMessageContaining(
					"Location 'vault://secret/my-config-loader/cloud/' must not end with a trailing slash");
		}
	}

	@Test
	public void shouldConsiderDisabledVault() {

		SpringApplication application = new SpringApplication(Config.class);
		application.setWebApplicationType(WebApplicationType.NONE);

		try (ConfigurableApplicationContext context = application.run("--spring.application.name=my-config-loader",
				"--spring.config.import=optional:vault:", "--spring.cloud.vault.enabled=false")) {

			assertThat(context.getEnvironment().getProperty("default-key")).isNull();
		}
	}

	private void rotateSecret(ConfigurableApplicationContext context, String value) {
		prepare().getVaultOperations().write("secret/my-config-loader", Collections.singletonMap("default-key", value));
		LeaseAwareVaultPropertySource source = (LeaseAwareVaultPropertySource) context.getEnvironment()
			.getPropertySources()
			.get("secret/my-config-loader");
		context.getBean(SecretLeaseContainer.class).rotate(source.getRequestedSecret());
	}

	@SpringBootConfiguration(proxyBeanMethods = false)
	@EnableAutoConfiguration
	private static final class Config {

	}

}
