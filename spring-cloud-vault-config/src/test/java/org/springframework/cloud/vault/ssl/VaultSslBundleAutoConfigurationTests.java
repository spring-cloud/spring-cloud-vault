/*
 * Copyright 2026-present the original author or authors.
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

package org.springframework.cloud.vault.ssl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.vault.config.VaultAutoConfiguration;
import org.springframework.cloud.vault.config.VaultObservationAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.vault.core.certificate.CertificateContainer;
import org.springframework.vault.core.certificate.CertificateRegistrar;

/**
 * Tests for {@link VaultSslBundleAutoConfiguration}.
 */
class VaultSslBundleAutoConfigurationTests {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(VaultAutoConfiguration.class, VaultSslBundleAutoConfiguration.class))
		.withPropertyValues("spring.cloud.vault.authentication=NONE");

	@Test
	void shouldBackOffWhenNoSslBundleIsConfigured() {
		this.contextRunner.run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(VaultSslBundleAutoConfiguration.class);
			assertThat(context).doesNotHaveBean(CertificateContainer.class);
			assertThat(context).doesNotHaveBean(VaultCertificateContainerSslBundleRegistrar.class);
		});
	}

	@Test
	void shouldBackOffWhenOnlyLifecyclePropertiesAreConfigured() {
		this.contextRunner.withPropertyValues("spring.cloud.vault.ssl.lifecycle.pki-mount=custom-pki").run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(VaultSslBundleAutoConfiguration.class);
			assertThat(context).doesNotHaveBean(CertificateContainer.class);
		});
	}

	@Test
	void shouldActivateWhenBundlePropertyIsConfigured() {
		this.contextRunner.withPropertyValues("spring.cloud.vault.ssl.bundle.my-bundle.role-name=my-role")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).hasSingleBean(VaultSslBundleAutoConfiguration.class);
				assertThat(context).hasSingleBean(CertificateContainer.class);
				assertThat(context).hasSingleBean(VaultCertificateContainerSslBundleRegistrar.class);
			});
	}

	@Test
	void shouldActivateWhenTrustBundlePropertyIsConfigured() {
		this.contextRunner.withPropertyValues("spring.cloud.vault.ssl.trust-bundle.my-trust.issuer=default")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).hasSingleBean(VaultSslBundleAutoConfiguration.class);
				assertThat(context).hasSingleBean(CertificateContainer.class);
				assertThat(context).hasSingleBean(VaultCertificateContainerSslBundleRegistrar.class);
			});
	}

	@Test
	void shouldActivateWhenCustomVaultSslBundleRegistrarBeanIsPresent() {
		this.contextRunner.withBean("customVaultSslBundleRegistrar", VaultSslBundleRegistrar.class, () -> registry -> {
		}).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).hasSingleBean(VaultSslBundleAutoConfiguration.class);
			assertThat(context).hasSingleBean(CertificateContainer.class);
			assertThat(context).hasSingleBean(VaultCertificateContainerSslBundleRegistrar.class);
		});
	}

	@Test
	void shouldActivateWhenCustomCertificateRegistrarBeanIsPresent() {
		this.contextRunner.withBean(CertificateRegistrar.class, () -> mock(CertificateRegistrar.class)).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).hasSingleBean(VaultSslBundleAutoConfiguration.class);
			assertThat(context).hasSingleBean(CertificateContainer.class);
		});
	}

	@Test
	void shouldNotCauseCircularReferenceWithSslBundlesAndObservationWhenUnconfigured() {
		new ApplicationContextRunner()
			.withConfiguration(
					AutoConfigurations.of(SslAutoConfiguration.class, VaultObservationAutoConfiguration.class,
							VaultAutoConfiguration.class, VaultSslBundleAutoConfiguration.class))
			.withUserConfiguration(SslDependentObservationConfiguration.class)
			.withPropertyValues("spring.cloud.vault.authentication=NONE")
			.run(context -> {
				assertThat(context).hasNotFailed();
				assertThat(context).doesNotHaveBean(VaultSslBundleAutoConfiguration.class);
				assertThat(context).hasSingleBean(SslBundles.class);
				assertThat(context).hasSingleBean(ObservationRegistry.class);
				assertThat(context).hasBean("observationVaultRestTemplateCustomizer");
			});
	}

	@Configuration(proxyBeanMethods = false)
	static class SslDependentObservationConfiguration {

		@Bean
		ObservationRegistry observationRegistry(SslBundles sslBundles) {
			return ObservationRegistry.create();
		}

	}

}
