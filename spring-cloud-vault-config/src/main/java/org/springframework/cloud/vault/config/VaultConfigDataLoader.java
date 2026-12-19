/*
 * Copyright 2019-present the original author or authors.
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

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.commons.logging.Log;
import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.boot.bootstrap.BootstrapContext;
import org.springframework.boot.bootstrap.BootstrapRegistry;
import org.springframework.boot.bootstrap.BootstrapRegistryInitializer;
import org.springframework.boot.bootstrap.ConfigurableBootstrapContext;
import org.springframework.boot.context.config.ConfigData;
import org.springframework.boot.context.config.ConfigDataLoader;
import org.springframework.boot.context.config.ConfigDataLoaderContext;
import org.springframework.boot.context.config.ConfigDataLocationNotFoundException;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.cloud.vault.config.VaultAutoConfiguration.TaskSchedulerWrapper;
import org.springframework.cloud.vault.config.VaultReactiveAutoConfiguration.ClientHttpConnectorWrapper;
import org.springframework.context.ApplicationEventPublisherAware;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.PropertySource;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.util.StringUtils;
import org.springframework.vault.VaultException;
import org.springframework.vault.authentication.AuthenticationStepsFactory;
import org.springframework.vault.authentication.ClientAuthentication;
import org.springframework.vault.authentication.ReactiveSessionManager;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.authentication.VaultTokenSupplier;
import org.springframework.vault.client.ClientHttpRequestFactoryFactory;
import org.springframework.vault.client.ReactiveVaultClient;
import org.springframework.vault.client.ReactiveVaultClients;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.client.RestTemplateFactory;
import org.springframework.vault.client.SimpleVaultEndpointProvider;
import org.springframework.vault.client.VaultClient;
import org.springframework.vault.client.VaultClient.Builder;
import org.springframework.vault.client.VaultEndpointProvider;
import org.springframework.vault.client.WebClientBuilder;
import org.springframework.vault.client.WebClientFactory;
import org.springframework.vault.config.AbstractVaultConfiguration.ClientFactoryWrapper;
import org.springframework.vault.core.ReactiveVaultTemplate;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.core.env.LeaseAwareVaultPropertySource;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.lease.event.LeaseErrorListener;
import org.springframework.vault.core.util.PropertyTransformer;
import org.springframework.vault.core.util.PropertyTransformers.KeyPrefixPropertyTransformer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * {@link ConfigDataLoader} for Vault for {@link VaultConfigLocation}. This class
 * materializes {@link PropertySource property sources} by using Vault and
 * {@link VaultConfigLocation}. This class also ensures that all necessary infrastructure
 * beans are registered in the {@link BootstrapRegistry}. Registrations made by this
 * config data loader are typically propagated into the {@link BeanFactory} as this
 * configuration mirrors to some extent {@link VaultAutoConfiguration} and
 * {@link VaultReactiveAutoConfiguration}.
 * <p>
 * Infrastructure beans can be customized by registering instances through
 * {@link BootstrapRegistryInitializer}.
 *
 * @author Mark Paluch
 * @author iyuzhang
 * @since 3.0
 * @see VaultConfigLocation
 * @see VaultAutoConfiguration
 * @see VaultReactiveAutoConfiguration
 */
public class VaultConfigDataLoader implements ConfigDataLoader<VaultConfigLocation> {

	private final static ConfigData SKIP_LOCATION = null;

	final static boolean reactorPresent = ClassUtils.isPresent("reactor.core.publisher.Flux",
			VaultConfigDataLoader.class.getClassLoader());

	final static boolean webclientPresent = ClassUtils.isPresent(
			"org.springframework.web.reactive.function.client.WebClient", VaultConfigDataLoader.class.getClassLoader());

	private final static boolean REGISTER_REACTIVE_INFRASTRUCTURE = reactorPresent && webclientPresent;

	private final DeferredLogFactory logFactory;

	public VaultConfigDataLoader(DeferredLogFactory logFactory) {
		this.logFactory = logFactory;
		reconfigureLoggers(logFactory);
	}

	@Override
	public ConfigData load(ConfigDataLoaderContext context, VaultConfigLocation location)
			throws ConfigDataLocationNotFoundException {

		ConfigurableBootstrapContext bootstrap = context.getBootstrapContext();
		VaultProperties vaultProperties = bootstrap.get(VaultProperties.class);

		if (!vaultProperties.isEnabled()) {
			return SKIP_LOCATION;
		}

		if (vaultProperties.getSession().getLifecycle().isEnabled()
				|| vaultProperties.getConfig().getLifecycle().isEnabled()) {
			registerVaultTaskScheduler(bootstrap);
		}

		registerImperativeInfrastructure(bootstrap, vaultProperties);

		if (REGISTER_REACTIVE_INFRASTRUCTURE && vaultProperties.getReactive().isEnabled()) {
			registerReactiveInfrastructure(bootstrap, vaultProperties);
		}

		registerVaultConfigTemplate(bootstrap, vaultProperties);

		if (vaultProperties.getConfig().getLifecycle().isEnabled()) {
			registerSecretLeaseContainer(bootstrap, new VaultConfiguration(vaultProperties));
		}

		return loadConfigData(location, bootstrap, vaultProperties);
	}

	private ConfigData loadConfigData(VaultConfigLocation location, ConfigurableBootstrapContext bootstrap,
			VaultProperties vaultProperties) {

		if (location.getSecretBackendMetadata() instanceof ApplicationEventPublisherAware) {

			bootstrap.addCloseListener(event -> {
				((ApplicationEventPublisherAware) location.getSecretBackendMetadata())
					.setApplicationEventPublisher(event.getApplicationContext());
			});
		}

		if (vaultProperties.getConfig().getLifecycle().isEnabled()) {

			RequestedSecret secret = getRequestedSecret(location.getSecretBackendMetadata());
			SecretLeaseContainer container = bootstrap.get(SecretLeaseContainer.class);

			Supplier<LeasedPropertySource> factory = () -> vaultProperties.isFailFast()
					? createLeasingPropertySourceFailFast(container, secret, location)
					: createLeasingPropertySource(container, secret, location);

			if (container instanceof ConfigDataSecretLeaseContainer managed) {
				return createConfigData(() -> managed.getOrLoad(secret, location, factory));
			}

			// We cannot observe unregistration in an application-provided container.
			return createConfigData(() -> factory.get().source());
		}

		return createConfigData(() -> {
			VaultConfigTemplate configTemplate = bootstrap.get(VaultConfigTemplate.class);

			return createVaultPropertySource(configTemplate, vaultProperties.isFailFast(),
					location.getSecretBackendMetadata());
		});
	}

	private void registerImperativeInfrastructure(ConfigurableBootstrapContext bootstrap,
			VaultProperties vaultProperties) {

		ImperativeInfrastructure infra = new ImperativeInfrastructure(bootstrap, vaultProperties, this.logFactory);

		infra.registerClientHttpRequestFactoryWrapper();
		infra.registerRestTemplateBuilder();
		infra.registerVaultRestTemplateFactory();
		infra.registerVaultClient();

		VaultProperties.AuthenticationMethod authentication = vaultProperties.getAuthentication();

		if (authentication == VaultProperties.AuthenticationMethod.NONE) {
			registerIfAbsent(bootstrap, "vaultTemplate", VaultTemplate.class,
					ctx -> new VaultTemplate(ctx.get(VaultClient.class)));
		}
		else {

			infra.registerClientAuthentication();

			if (!REGISTER_REACTIVE_INFRASTRUCTURE || !vaultProperties.getReactive().isEnabled()) {
				infra.registerVaultSessionManager();
			}

			registerIfAbsent(bootstrap, "vaultTemplate", VaultTemplate.class,
					ctx -> new VaultTemplate(bootstrap.get(VaultClient.class), bootstrap.get(SessionManager.class)));
		}
	}

	private void registerReactiveInfrastructure(ConfigurableBootstrapContext bootstrap,
			VaultProperties vaultProperties) {

		ReactiveInfrastructure reactiveInfrastructure = new ReactiveInfrastructure(bootstrap, vaultProperties,
				this.logFactory);
		reactiveInfrastructure.registerClientHttpConnectorWrapper();
		reactiveInfrastructure.registerWebClientBuilder();
		reactiveInfrastructure.registerWebClientFactory();
		reactiveInfrastructure.registerVaultClient();

		VaultProperties.AuthenticationMethod authentication = vaultProperties.getAuthentication();

		if (authentication == VaultProperties.AuthenticationMethod.NONE) {
			registerIfAbsent(bootstrap, "reactiveVaultTemplate", ReactiveVaultTemplate.class,
					ctx -> new ReactiveVaultTemplate(ctx.get(ReactiveVaultClient.class)));
		}
		else {

			reactiveInfrastructure.registerTokenSupplier();
			reactiveInfrastructure.registerReactiveSessionManager();
			reactiveInfrastructure.registerSessionManager();

			registerIfAbsent(bootstrap, "reactiveVaultTemplate", ReactiveVaultTemplate.class,
					ctx -> new ReactiveVaultTemplate(bootstrap.get(ReactiveVaultClient.class),
							bootstrap.get(ReactiveSessionManager.class)));
		}
	}

	static ConfigData createConfigData(Supplier<PropertySource<?>> propertySourceSupplier) {
		return new ConfigData(Collections.singleton(propertySourceSupplier.get()));
	}

	private void registerVaultConfigTemplate(ConfigurableBootstrapContext bootstrap, VaultProperties vaultProperties) {
		bootstrap.registerIfAbsent(VaultConfigTemplate.class,
				ctx -> new VaultConfigTemplate(ctx.get(VaultTemplate.class), vaultProperties));
	}

	private void registerVaultTaskScheduler(ConfigurableBootstrapContext bootstrap) {
		registerIfAbsent(bootstrap, "vaultTaskScheduler", TaskSchedulerWrapper.class, () -> {

			ThreadPoolTaskScheduler scheduler = VaultConfiguration.createScheduler();

			scheduler.afterPropertiesSet();

			// avoid double-initialization
			return new TaskSchedulerWrapper(scheduler, false);
		}, ConfigurableApplicationContext::registerShutdownHook);
	}

	private void registerSecretLeaseContainer(ConfigurableBootstrapContext bootstrap,
			VaultConfiguration vaultConfiguration) {
		registerIfAbsent(bootstrap, "secretLeaseContainer", SecretLeaseContainer.class, ctx -> {

			SessionManager sessionManager = ctx.isRegistered(SessionManager.class) ? ctx.get(SessionManager.class)
					: null;
			SecretLeaseContainer container = new ConfigDataSecretLeaseContainer(ctx.get(VaultTemplate.class),
					ctx.get(TaskSchedulerWrapper.class).getTaskScheduler());
			vaultConfiguration.configureSecretLeaseContainer(container, sessionManager);

			try {
				container.afterPropertiesSet();
			}
			catch (Exception e) {
				ReflectionUtils.rethrowRuntimeException(e);
			}
			container.start();

			return container;
		}, ConfigurableApplicationContext::registerShutdownHook,
				List.of("vaultTaskScheduler", "vaultSessionManager", "reactiveVaultSessionManager"));
	}

	private PropertySource<?> createVaultPropertySource(VaultConfigOperations configOperations, boolean failFast,
			SecretBackendMetadata accessor) {

		VaultPropertySource vaultPropertySource = new VaultPropertySource(configOperations, failFast, accessor);
		vaultPropertySource.init();
		return vaultPropertySource;
	}

	private LeasedPropertySource createLeasingPropertySource(SecretLeaseContainer secretLeaseContainer,
			RequestedSecret secret, VaultConfigLocation location) {

		SecretBackendMetadata accessor = location.getSecretBackendMetadata();
		if (accessor instanceof LeasingSecretBackendMetadata) {
			((LeasingSecretBackendMetadata) accessor).beforeRegistration(secret, secretLeaseContainer);
		}

		PropertyTransformer transformer = accessor.getPropertyTransformer();
		LeaseAwareVaultPropertySource propertySource = new LeaseAwareVaultPropertySource(accessor.getName(),
				secretLeaseContainer, secret, transformer);

		if (accessor instanceof LeasingSecretBackendMetadata) {
			((LeasingSecretBackendMetadata) accessor).afterRegistration(secret, secretLeaseContainer);
		}

		return new LeasedPropertySource(location, LeasedPropertySource.getTransformerKey(transformer), propertySource);
	}

	private LeasedPropertySource createLeasingPropertySourceFailFast(SecretLeaseContainer secretLeaseContainer,
			RequestedSecret secret, VaultConfigLocation location) {

		final AtomicReference<Exception> errorRef = new AtomicReference<>();

		LeaseErrorListener errorListener = (leaseEvent, exception) -> {

			if (leaseEvent.getSource() == secret) {
				errorRef.compareAndSet(null, exception);
			}
		};

		secretLeaseContainer.addErrorListener(errorListener);
		try {
			return createLeasingPropertySource(secretLeaseContainer, secret, location);
		}
		finally {
			secretLeaseContainer.removeLeaseErrorListener(errorListener);

			Exception exception = errorRef.get();
			if (exception != null) {
				if (exception instanceof VaultException) {
					throw (VaultException) exception;
				}
				throw new VaultException(
						String.format("Cannot initialize PropertySource for secret at %s", secret.getPath()),
						exception);
			}
		}
	}

	private RequestedSecret getRequestedSecret(SecretBackendMetadata accessor) {

		if (accessor instanceof LeasingSecretBackendMetadata) {

			LeasingSecretBackendMetadata leasingBackend = (LeasingSecretBackendMetadata) accessor;
			return RequestedSecret.from(leasingBackend.getLeaseMode(), accessor.getPath());
		}

		if (accessor instanceof KeyValueSecretBackendMetadata) {
			return RequestedSecret.rotating(accessor.getPath());
		}

		return RequestedSecret.renewable(accessor.getPath());
	}

	static <T> void registerIfAbsent(ConfigurableBootstrapContext bootstrap, String beanName, Class<T> instanceType,
			Supplier<T> instanceSupplier) {
		registerIfAbsent(bootstrap, beanName, instanceType, ctx -> instanceSupplier.get(), ctx -> {
		}, Collections.emptyList());
	}

	static <T> void registerIfAbsent(ConfigurableBootstrapContext bootstrap, String beanName, Class<T> instanceType,
			Supplier<T> instanceSupplier, Consumer<ConfigurableApplicationContext> contextCustomizer) {
		registerIfAbsent(bootstrap, beanName, instanceType, ctx -> instanceSupplier.get(), contextCustomizer,
				Collections.emptyList());
	}

	static <T> void registerIfAbsent(ConfigurableBootstrapContext bootstrap, String beanName, Class<T> instanceType,
			Function<BootstrapContext, T> instanceSupplier) {
		registerIfAbsent(bootstrap, beanName, instanceType, instanceSupplier, ctx -> {
		}, Collections.emptyList());
	}

	static <T> void registerIfAbsent(ConfigurableBootstrapContext bootstrap, String beanName, Class<T> instanceType,
			Function<BootstrapContext, T> instanceSupplier, Consumer<ConfigurableApplicationContext> contextCustomizer,
			Collection<String> dependsOn) {

		bootstrap.registerIfAbsent(instanceType, instanceSupplier::apply);

		bootstrap.addCloseListener(event -> {

			GenericApplicationContext gac = (GenericApplicationContext) event.getApplicationContext();

			ConfigurableListableBeanFactory factory = gac.getBeanFactory();

			if (factory.containsSingleton(beanName) || factory.containsBeanDefinition(beanName)) {
				return;
			}

			contextCustomizer.accept(gac);
			T instance = event.getBootstrapContext().get(instanceType);

			factory.registerSingleton(beanName, instance);

			if (instance instanceof DisposableBean db) {

				if (factory instanceof DefaultSingletonBeanRegistry dsbr) {
					dsbr.registerDisposableBean(beanName, db);

					for (String dependencyName : dependsOn) {
						dsbr.registerDependentBean(dependencyName, beanName);
					}
				}
			}
		});
	}

	static void reconfigureLoggers(DeferredLogFactory logFactory) {

		List<Class<?>> loggers = Arrays.asList(ClientHttpRequestFactoryFactory.class, VaultPropertySource.class,
				LeaseAwareVaultPropertySource.class,
				forName("org.springframework.vault.core.lease.SecretLeaseContainer$LeaseRenewalScheduler"),
				forName("org.springframework.vault.core.lease.SecretLeaseEventPublisher$LoggingErrorListener"));

		loggers.forEach(it -> reconfigureLogger(it, logFactory));
	}

	static void reconfigureLogger(Class<?> type, DeferredLogFactory logFactory) {

		ReflectionUtils.doWithFields(type, field -> {

			field.setAccessible(true);
			field.set(null, logFactory.getLog(type));
		}, VaultConfigDataLoader::isUpdateableLogField);
	}

	static void reconfigureLogger(Object object, DeferredLogFactory logFactory) {

		ReflectionUtils.doWithFields(object.getClass(), field -> {

			field.setAccessible(true);
			field.set(object, logFactory.getLog(object.getClass()));
		}, VaultConfigDataLoader::isUpdateableLogField);
	}

	static boolean isUpdateableLogField(Field field) {
		return !Modifier.isFinal(field.getModifiers()) && field.getType().isAssignableFrom(Log.class);
	}

	@Nullable static Class<?> forName(String name) {
		try {
			return ClassUtils.forName(name, VaultConfigDataLocationResolver.class.getClassLoader());
		}
		catch (ClassNotFoundException e) {
			return null;
		}
	}

	/**
	 * Retain each live property source for the lifetime of its lease registration.
	 */
	private static final class ConfigDataSecretLeaseContainer extends SecretLeaseContainer {

		private final Map<RequestedSecret, PropertySourceRegistration> registrations = new ConcurrentHashMap<>();

		ConfigDataSecretLeaseContainer(VaultOperations operations, TaskScheduler scheduler) {
			super(operations, scheduler);
		}

		PropertySource<?> getOrLoad(RequestedSecret secret, VaultConfigLocation location,
				Supplier<LeasedPropertySource> factory) {

			// Run registration callbacks outside the map computation as they may
			// unregister the secret.
			PropertySourceRegistration registration = this.registrations.computeIfAbsent(secret,
					key -> new PropertySourceRegistration());
			return registration.getOrLoad(location, factory);
		}

		@Override
		public boolean unregister(RequestedSecret secret) {
			boolean removed = super.unregister(secret);
			if (removed) {
				this.registrations.remove(secret);
			}
			return removed;
		}

	}

	private static final class PropertySourceRegistration {

		@Nullable private LeasedPropertySource current;

		synchronized PropertySource<?> getOrLoad(VaultConfigLocation location, Supplier<LeasedPropertySource> factory) {

			// Duplicate registrations do not replay the initial lease event. Keep only
			// the current mapping as previous sources can miss rotations.
			if (this.current == null || !this.current.matches(location)) {
				this.current = factory.get();
			}
			return this.current.source();
		}

	}

	private record LeasedPropertySource(VaultConfigLocation location, Object transformerKey,
			LeaseAwareVaultPropertySource source) {

		boolean matches(VaultConfigLocation other) {
			return this.location.equals(other) && this.transformerKey
				.equals(getTransformerKey(other.getSecretBackendMetadata().getPropertyTransformer()));
		}

		private static Object getTransformerKey(PropertyTransformer transformer) {

			// Compare built-in mappings by value as they are recreated on each refresh.
			if (transformer instanceof KeyPrefixPropertyTransformer prefixer) {
				return prefixer.getPropertyNamePrefix();
			}
			if (transformer.getClass() == PropertyNameTransformer.class) {
				return ((PropertyNameTransformer) transformer).getNameMapping();
			}
			return transformer;
		}

	}

	/**
	 * Support class to register imperative infrastructure bootstrap instances and beans.
	 * <p>
	 * Mirrors {@link VaultAutoConfiguration}.
	 */
	static class ImperativeInfrastructure {

		private final ConfigurableBootstrapContext bootstrap;

		private final VaultProperties vaultProperties;

		private final VaultConfiguration configuration;

		private final VaultEndpointProvider endpointProvider;

		private final DeferredLogFactory logFactory;

		ImperativeInfrastructure(ConfigurableBootstrapContext bootstrap, VaultProperties vaultProperties,
				DeferredLogFactory logFactory) {
			this.bootstrap = bootstrap;
			this.vaultProperties = vaultProperties;
			this.configuration = new VaultConfiguration(vaultProperties);
			this.endpointProvider = SimpleVaultEndpointProvider.of(this.configuration.createVaultEndpoint());
			this.logFactory = logFactory;
		}

		void registerClientHttpRequestFactoryWrapper() {
			registerIfAbsent(this.bootstrap, "clientHttpRequestFactoryWrapper", ClientFactoryWrapper.class, () -> {

				ClientHttpRequestFactory factory = this.configuration.createClientHttpRequestFactory();

				// early initialization
				try {
					new ClientFactoryWrapper(factory).afterPropertiesSet();
				}
				catch (Exception e) {
					ReflectionUtils.rethrowRuntimeException(e);
				}

				return new NonInitializingClientFactoryWrapper(factory);
			});
		}

		void registerRestTemplateBuilder() {
			// not a bean
			this.bootstrap.registerIfAbsent(RestTemplateBuilder.class,
					ctx -> this.configuration.createRestTemplateBuilder(
							ctx.get(ClientFactoryWrapper.class).getClientHttpRequestFactory(), this.endpointProvider,
							Collections.emptyList(), Collections.emptyList()));
		}

		void registerVaultRestTemplateFactory() {
			registerIfAbsent(this.bootstrap, "vaultRestTemplateFactory", RestTemplateFactory.class,
					ctx -> new DefaultRestTemplateFactory(
							ctx.get(ClientFactoryWrapper.class).getClientHttpRequestFactory(),
							requestFactory -> this.configuration.createRestTemplateBuilder(requestFactory,
									this.endpointProvider, Collections.emptyList(), Collections.emptyList())));
		}

		void registerVaultClient() {
			registerIfAbsent(this.bootstrap, "vaultClient", VaultClient.class, ctx -> {

				RestTemplate restTemplate = ctx.get(RestTemplateFactory.class).create();
				Builder builder = VaultClient.builder(restTemplate).endpoint(this.endpointProvider);
				if (StringUtils.hasText(this.vaultProperties.getNamespace())) {
					builder.defaultNamespace(this.vaultProperties.getNamespace());
				}
				return builder.build();
			});
		}

		void registerClientAuthentication() {
			registerIfAbsent(this.bootstrap, "clientAuthentication", ClientAuthentication.class, ctx -> {

				ClientHttpRequestFactory factory = this.bootstrap.get(ClientFactoryWrapper.class)
					.getClientHttpRequestFactory();
				VaultClient vaultClient = ctx.get(VaultClient.class);
				RestClient restClient = RestClient.builder().requestFactory(factory).build();

				ClientAuthenticationFactory authenticationFactory = new ClientAuthenticationFactory(
						this.vaultProperties, vaultClient, restClient);
				return authenticationFactory.createClientAuthentication();
			});
		}

		void registerVaultSessionManager() {
			registerIfAbsent(this.bootstrap, "vaultSessionManager", SessionManager.class, ctx -> {
				SessionManager sessionManager = this.configuration.createSessionManager(
						ctx.get(ClientAuthentication.class),
						() -> ctx.get(TaskSchedulerWrapper.class).getTaskScheduler(), ctx.get(VaultClient.class));
				reconfigureLogger(sessionManager, this.logFactory);
				return sessionManager;
			}, ctx -> {
			}, List.of("clientHttpRequestFactoryWrapper"));
		}

	}

	/**
	 * Support class to register reactive infrastructure bootstrap instances and beans.
	 * Mirrors {@link VaultReactiveAutoConfiguration}.
	 */
	static class ReactiveInfrastructure {

		private final ConfigurableBootstrapContext bootstrap;

		private final VaultProperties vaultProperties;

		private final VaultReactiveConfiguration configuration;

		private final VaultEndpointProvider endpointProvider;

		private final DeferredLogFactory logFactory;

		ReactiveInfrastructure(ConfigurableBootstrapContext bootstrap, VaultProperties vaultProperties,
				DeferredLogFactory logFactory) {
			this.bootstrap = bootstrap;
			this.vaultProperties = vaultProperties;
			this.configuration = new VaultReactiveConfiguration(vaultProperties);
			this.endpointProvider = SimpleVaultEndpointProvider
				.of(new VaultConfiguration(vaultProperties).createVaultEndpoint());
			this.logFactory = logFactory;
		}

		void registerClientHttpConnectorWrapper() {
			registerIfAbsent(this.bootstrap, "clientHttpConnectorWrapper", ClientHttpConnectorWrapper.class,
					() -> new ClientHttpConnectorWrapper(this.configuration.createClientHttpConnector()));
		}

		public void registerWebClientBuilder() {
			// not a bean
			this.bootstrap.registerIfAbsent(WebClientBuilder.class,
					ctx -> this.configuration.createWebClientBuilder(
							ctx.get(ClientHttpConnectorWrapper.class).getConnector(), this.endpointProvider,
							Collections.emptyList()));
		}

		void registerWebClientFactory() {
			registerIfAbsent(this.bootstrap, "vaultWebClientFactory", WebClientFactory.class,
					ctx -> new DefaultWebClientFactory(ctx.get(ClientHttpConnectorWrapper.class).getConnector(),
							connector -> this.configuration.createWebClientBuilder(connector, this.endpointProvider,
									Collections.emptyList())));
		}

		void registerVaultClient() {
			registerIfAbsent(this.bootstrap, "reactiveVaultClient", ReactiveVaultClient.class, ctx -> {

				WebClient webClient = ctx.get(WebClientFactory.class).create();
				ReactiveVaultClient.Builder builder = ReactiveVaultClient.builder(webClient)
					.endpoint(ReactiveVaultClients.wrap(this.endpointProvider));
				if (StringUtils.hasText(this.vaultProperties.getNamespace())) {
					builder.defaultNamespace(this.vaultProperties.getNamespace());
				}
				return builder.build();
			});
		}

		void registerTokenSupplier() {

			registerIfAbsent(this.bootstrap, "vaultTokenSupplier", VaultTokenSupplier.class, ctx -> {
				return this.configuration.createVaultTokenSupplier(ctx.get(ReactiveVaultClient.class),
						ctx.get(WebClientFactory.class).create(), () -> {
							if (this.bootstrap.isRegistered(AuthenticationStepsFactory.class)) {
								return this.bootstrap.get(AuthenticationStepsFactory.class);
							}

							return null;
						}, () -> {
							if (this.bootstrap.isRegistered(ClientAuthentication.class)) {
								return this.bootstrap.get(ClientAuthentication.class);
							}

							return null;
						});
			});
		}

		void registerReactiveSessionManager() {

			registerIfAbsent(this.bootstrap, "reactiveVaultSessionManager", ReactiveSessionManager.class,
					ctx -> this.configuration.createReactiveSessionManager(ctx.get(VaultTokenSupplier.class),
							() -> ctx.get(TaskSchedulerWrapper.class).getTaskScheduler(),
							ctx.get(ReactiveVaultClient.class)),
					ctx -> {
					}, List.of("clientHttpConnectorWrapper"));
		}

		void registerSessionManager() {
			registerIfAbsent(this.bootstrap, "vaultSessionManager", SessionManager.class, ctx -> {
				SessionManager sessionManager = this.configuration
					.createSessionManager(ctx.get(ReactiveSessionManager.class));
				reconfigureLogger(sessionManager, this.logFactory);
				return sessionManager;
			});
		}

	}

	/**
	 * Wrapper for {@link ClientHttpRequestFactory} that suppresses
	 * {@link #afterPropertiesSet()} to avoid double-initialization.
	 */
	private static class NonInitializingClientFactoryWrapper extends ClientFactoryWrapper {

		NonInitializingClientFactoryWrapper(ClientHttpRequestFactory clientHttpRequestFactory) {
			super(clientHttpRequestFactory);
		}

		@Override
		public void afterPropertiesSet() {
		}

	}

}
