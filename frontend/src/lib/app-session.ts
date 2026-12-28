import { computed, nextTick, onMounted, onUnmounted, provide, reactive, ref, type Ref } from 'vue';
import { useI18n } from 'vue-i18n';
import { useRoute, useRouter } from 'vue-router';
import { linkedRecordPath, panelPaths } from '../router';
import type { AppPanel } from '../navigation';
import { ApiError, authApi, type AuthUser } from '../api/auth';
import { passkeysApi, supportsPasskeys } from '../api/passkeys';
import type { ManagedUser } from '../api/users';
import type { SecurityResult } from '../api/accountSecurity';
import { unsubscribeLocalBrowser } from './browserNotifications';
import { createOfflineSync, offlineSyncKey } from './offline-sync';
import { clearOfflineSites, readOfflineState } from './offline-sites.js';
import { loadUiPreferences, clearUiPreferences } from './ui-preferences';

export function useAppSession(panel: Ref<AppPanel>, homeSiteId: Ref<string | null>) {
  const { te, locale } = useI18n({ useScope: 'global' });
  const router = useRouter();
  const route = useRoute();
  const mode = ref<'loading' | 'setup' | 'register' | 'login' | 'account' | 'error'>('loading');
  const user = ref<AuthUser | null>(null);
  const offlineSync = createOfflineSync(() => (mode.value === 'account' ? user.value?.id : undefined));
  provide(offlineSyncKey, offlineSync);
  const mobilePairingCode = ref('');
  const confirmationPurpose = ref<'activation' | 'email-change'>('activation');
  const emailChangeSuccess = ref(false);
  const activationToken = ref('');
  const showActivation = ref(false);
  const activationGeneration = ref(0);
  const activationEmail = ref('');
  const activationCreated = ref(false);
  const activationSuccess = ref(false);

  function closeActivation() {
    showActivation.value = false;
    activationToken.value = '';
    mode.value = user.value ? 'account' : 'login';
  }
  async function activated(email: string) {
    closeActivation();
    loginForm.email = email;
    if (confirmationPurpose.value === 'email-change') {
      sessionRevoked(email);
      error.value = '';
      fields.value = {};
      securityNotice.value = '';
      emailChangeSuccess.value = true;
      void unsubscribeLocalBrowser();
      await load();
    } else activationSuccess.value = true;
  }
  const recoveryToken = ref('');
  const showRecovery = ref(false);
  const recoveryGeneration = ref(0);
  const recoveryNotice = ref(false);
  const busy = ref(false);
  const securityNotice = ref<SecurityResult | ''>('');
  const error = ref('');
  const oidcEnabled = ref(false);
  const localEnabled = ref(true);
  const passkeysAvailable = ref(false);
  const passkeysEnabled = computed(() => passkeysAvailable.value && supportsPasskeys());
  const registrationEnabled = ref(false);
  const oidcNotice = ref(false);
  const fields = ref<Record<string, string>>({});
  const setupForm = reactive({ token: '', name: '', email: '', password: '', password_confirmation: '' });
  const loginForm = reactive({ email: '', password: '' });

  function resetPage() {
    panel.value = 'home';
    homeSiteId.value = null;
  }

  function clearSetupSecrets() {
    setupForm.token = setupForm.password = setupForm.password_confirmation = '';
  }

  function errorKey(key: string): string {
    return /^(auth\.(errors|validation)|accountActivation)\.[A-Za-z]+$/.test(key) && te(key)
      ? key
      : 'auth.errors.requestFailed';
  }

  function showError(cause: unknown) {
    if (cause instanceof ApiError && cause.code === 'accountActivation.required') {
      confirmationPurpose.value = 'activation';
      activationEmail.value = loginForm.email;
      activationCreated.value = false;
      showActivation.value = true;
      loginForm.password = '';
      return;
    }
    securityNotice.value = '';
    error.value = errorKey(cause instanceof ApiError ? cause.code : 'auth.errors.requestFailed');
    fields.value = {};
    if (cause instanceof ApiError) {
      for (const [field, messages] of Object.entries(cause.fields)) {
        if (typeof messages[0] === 'string') fields.value[field] = errorKey(messages[0]);
      }
      if (cause.code === 'auth.errors.setupClosed') mode.value = 'login';
      if (cause.status === 401) {
        panel.value = 'home';

        user.value = null;
        void discardOfflineDirectory();
        mode.value = 'login';
      }
    }
  }

  // The provider returns to /. Carry only a registered menu path in this tab, never query or fragment data.
  const oidcMenuKey = 'canabicultarr.oidcMenu';
  function menuPath(path: string | null) {
    return router.getRoutes().find(item => item.meta.panel && item.path === path && path !== panelPaths.home)?.path;
  }
  function rememberOidcMenu() {
    try {
      const path = linkedRecordPath(route.redirectedFrom?.path ?? null) ?? menuPath(route.path);
      if (path) sessionStorage.setItem(oidcMenuKey, path);
      else sessionStorage.removeItem(oidcMenuKey);
    } catch {
      // Sign-in still works if browser storage is disabled.
    }
  }
  function takeOidcMenu() {
    try {
      const path = sessionStorage.getItem(oidcMenuKey);
      sessionStorage.removeItem(oidcMenuKey);
      return route.fullPath === panelPaths.home ? linkedRecordPath(path) ?? menuPath(path) : undefined;
    } catch {
      return undefined;
    }
  }

  let startupController: AbortController | null = null;
  const startupScreen = computed(
    () => !showRecovery.value && !showActivation.value && (mode.value === 'loading' || mode.value === 'error'),
  );
  async function load() {
    const oidcMenu = takeOidcMenu();
    startupController?.abort();
    const controller = new AbortController();
    startupController = controller;
    const timeout = window.setTimeout(() => controller.abort(), 15000);
    resetPage();

    securityNotice.value = '';
    mode.value = 'loading';
    error.value = '';
    try {
      const [status, oidc] = await Promise.all([authApi.status(controller.signal), authApi.oidcStatus(controller.signal)]);
      oidcEnabled.value = oidc.enabled;
      localEnabled.value = status.localEnabled !== false;
      passkeysAvailable.value = status.passkeysAvailable === true;
      registrationEnabled.value = status.registrationEnabled === true;
      oidcNotice.value = oidc.result === 'linked';
      if (oidc.result && oidc.result !== 'linked') error.value = errorKey(oidc.result);
      if (status.requiresSetup) {
        void discardOfflineDirectory();
        mode.value = 'setup';
        return;
      }
      try {
        user.value = await authApi.user(controller.signal);
        await loadUiPreferences(user.value.id);
        if (startupController !== controller) return;
        if (oidcMenu && oidc.enabled && !oidc.result && route.fullPath === panelPaths.home) {
          await router.replace(oidcMenu);
          if (startupController !== controller) return;
        }
        mode.value = 'account';
        void offlineSync.resume();
      } catch (cause) {
        if (cause instanceof ApiError && cause.status === 401) {
          mode.value = 'login';
          void discardOfflineDirectory();
        } else throw cause;
      }
    } catch (cause) {
      if (startupController !== controller) return;
      mode.value = 'error';
      showError(controller.signal.aborted ? new ApiError(0, 'auth.errors.requestTimedOut') : cause);
    } finally {
      window.clearTimeout(timeout);
      if (startupController === controller) startupController = null;
    }
  }

  async function submit(kind: 'setup' | 'register' | 'login' | 'passkey') {
    if (busy.value) return;
    securityNotice.value = '';
    recoveryNotice.value = false;
    busy.value = true;
    error.value = '';
    fields.value = {};
    try {
      if (kind === 'setup' || kind === 'register') {
        const input = { ...setupForm, locale: locale.value === 'fr' ? ('fr' as const) : ('en' as const) };
        if (kind === 'setup') await authApi.setup(input);
        else {
          const { token: _token, ...registration } = input;
          await authApi.register(registration);
        }
        confirmationPurpose.value = 'activation';
        activationEmail.value = setupForm.email;
        activationCreated.value = true;
        activationToken.value = '';
        clearSetupSecrets();
        showActivation.value = true;
        mode.value = 'login';
        return;
      }
      user.value =
        kind === 'passkey' ? await passkeysApi.authenticate() : await authApi.login(loginForm.email, loginForm.password);
      await loadUiPreferences(user.value.id);
      clearSetupSecrets();
      loginForm.password = '';
      panel.value = 'home';
      mode.value = 'account';
      void offlineSync.resume();
    } catch (cause) {
      showError(cause);
    } finally {
      busy.value = false;
    }
  }

  async function setupOidc() {
    if (busy.value) return;
    busy.value = true;
    error.value = '';
    fields.value = {};
    try {
      const { url } = await authApi.setupOidc(setupForm.token);
      clearSetupSecrets();
      window.location.assign(url);
    } catch (cause) {
      showError(cause);
    } finally {
      busy.value = false;
    }
  }

  async function linkOidc() {
    busy.value = true;
    error.value = '';
    try {
      const { url } = await authApi.linkOidc();
      window.location.assign(url);
    } catch (cause) {
      showError(cause);
      busy.value = false;
    }
  }

  function discardOfflineDirectory() {
    offlineSync.reset();
    return window.isSecureContext && typeof indexedDB !== 'undefined'
      ? clearOfflineSites().catch(() => {})
      : Promise.resolve();
  }

  const confirmOfflineLogout = ref(false);
  async function requestLogout() {
    if (window.isSecureContext && typeof indexedDB !== 'undefined') {
      const local = await readOfflineState().catch(() => null);
      if (local?.outbox?.count) {
        confirmOfflineLogout.value = true;
        return;
      }
    }
    await logout();
  }

  async function logout() {
    confirmOfflineLogout.value = false;
    resetPage();
    busy.value = true;
    error.value = '';
    try {
      await discardOfflineDirectory();
      await authApi.logout();
      await discardOfflineDirectory();
      await router.replace('/');
      mobilePairingCode.value = '';
      clearUiPreferences();
      void unsubscribeLocalBrowser();
      user.value = null;

      mode.value = 'login';
      loginForm.password = '';
    } catch (cause) {
      showError(cause);
    } finally {
      busy.value = false;
    }
  }

  function sessionRevoked(email: string) {
    void discardOfflineDirectory();
    mobilePairingCode.value = '';
    resetPage();
    user.value = null;

    loginForm.email = email;
    loginForm.password = '';
    mode.value = 'login';
    error.value = 'auth.errors.sessionChanged';
  }

  async function userUpdated(updated: ManagedUser) {
    if (updated.id !== user.value?.id) return;
    try {
      user.value = await authApi.user();
    } catch (cause) {
      showError(cause);
    }
  }

  async function leaveForbiddenRoute() {
    const deniedPath = route.fullPath;
    resetPage();
    if (deniedPath === panelPaths.home) return;
    // Unmount the denied view before navigating so its draft guard cannot hold the redirect.
    await nextTick();
    if (mode.value === 'account' && route.fullPath === deniedPath) await router.replace(panelPaths.home);
  }

  let recoveringAccess = false;
  async function accessLost(cause: ApiError, foreground = true) {
    if (cause.status !== 403) {
      homeSiteId.value = null;
      showError(cause);
      return;
    }
    const sessionUser = user.value;
    if (!foreground || recoveringAccess || mode.value !== 'account' || !sessionUser) return;

    recoveringAccess = true;
    showError(new ApiError(403, 'auth.errors.forbidden'));
    try {
      await leaveForbiddenRoute();
      if (user.value !== sessionUser || mode.value !== 'account') return;
      const refreshed = await authApi.user(AbortSignal.timeout(10000));
      if (user.value === sessionUser && mode.value === 'account') user.value = refreshed;
    } catch (error) {
      if (user.value === sessionUser && error instanceof ApiError && error.status === 401) showError(error);
    } finally {
      recoveringAccess = false;
    }
  }

  function accountSecured(result: SecurityResult) {
    const email = user.value?.email ?? '';
    sessionRevoked(email);
    error.value = '';
    fields.value = {};
    clearSetupSecrets();
    securityNotice.value = result;
    void unsubscribeLocalBrowser();
  }

  function openRecovery() {
    loginForm.password = '';
    error.value = '';
    fields.value = {};
    securityNotice.value = '';
    recoveryNotice.value = false;
    showRecovery.value = true;
  }
  function closeRecovery() {
    recoveryToken.value = '';
    showRecovery.value = false;
    void load();
  }
  function passwordRecovered(email: string) {
    recoveryToken.value = '';
    showRecovery.value = false;
    sessionRevoked(email);
    error.value = '';
    fields.value = {};
    securityNotice.value = '';
    recoveryNotice.value = true;
    clearSetupSecrets();
    void unsubscribeLocalBrowser();
  }
  function captureAccountLink() {
    const hash = window.location.hash;
    const separator = hash.indexOf('=');
    if (separator < 0) return;
    const kind = hash.slice(1, separator);
    const token = hash.slice(separator + 1);

    if (kind === 'mobile-pairing') {
      if (window.location.protocol === 'https:' && window.isSecureContext && /^[A-Za-z0-9_-]{43}$/.test(token)) {
        mobilePairingCode.value = token;
      }
    } else if (kind === 'native-pairing') {
      // Only a native app may redeem this secret. Remove it from browser history.
      window.history.replaceState(window.history.state, '', window.location.pathname + window.location.search);
    } else if (kind === 'confirm-email' || kind === 'activate-account') {
      confirmationPurpose.value = kind === 'confirm-email' ? 'email-change' : 'activation';
      activationGeneration.value++;
      activationToken.value = token || 'invalid';
      if (kind === 'confirm-email') activationEmail.value = '';
      activationCreated.value = false;
      showActivation.value = true;
      showRecovery.value = false;
    } else if (kind === 'reset-password') {
      recoveryToken.value = token || 'invalid';
      recoveryGeneration.value++;
      showRecovery.value = true;
      loginForm.password = '';
      clearSetupSecrets();
    } else {
      return;
    }
    void router.replace({ hash: '' });
  }

  captureAccountLink();
  onMounted(() => {
    window.addEventListener('hashchange', captureAccountLink);
    if (!showRecovery.value) void load();
  });
  onUnmounted(() => {
    startupController?.abort();
    window.removeEventListener('hashchange', captureAccountLink);
  });

  return {
    signIn: {
      mode,
      busy,
      error,
      fields,
      loginForm,
      setupForm,
      localEnabled,
      registrationEnabled,
      passkeysEnabled,
      oidcEnabled,
      rememberOidcMenu,
      submit,
      setupOidc,
      openRecovery,
      securityNotice,
      activationSuccess,
      recoveryNotice,
      mobilePairingCode,
    },
    mode,
    user,
    busy,
    error,
    startupScreen,
    load,
    showError,
    accessLost,
    leaveForbiddenRoute,
    oidcEnabled,
    passkeysAvailable,
    oidcNotice,
    linkOidc,
    confirmOfflineLogout,
    requestLogout,
    logout,
    accountSecured,
    userUpdated,
    sessionRevoked,
    mobilePairingCode,
    showActivation,
    activationToken,
    activationGeneration,
    activationEmail,
    activationCreated,
    confirmationPurpose,
    emailChangeSuccess,
    closeActivation,
    activated,
    showRecovery,
    recoveryGeneration,
    recoveryToken,
    closeRecovery,
    passwordRecovered,
  };
}
