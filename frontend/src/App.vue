<script setup lang="ts">
import { useFeedback } from './lib/feedback';
import AppFooter from './components/AppFooter.vue';
import BackToTop from './components/BackToTop.vue';
import './styles/account.css';
import emailChangeEn from './locales/en/email-change.json';
import emailChangeFr from './locales/fr/email-change.json';
import activationEn from './locales/en/account-activation.json';
import activationFr from './locales/fr/account-activation.json';
import AppIcon from './components/AppIcon.vue';
import ListActionButton from './components/ListActionButton.vue';
import OfflineSyncNotice from './components/OfflineSyncNotice.vue';
import { insightPreferenceScope } from './lib/insight-preferences';
import { useRoute, useRouter, type LocationQueryRaw } from 'vue-router';
import { panelPaths } from './router';
import { connectionTabs, hardwareTabs, settingsTabs, tabAtPath } from './tab-paths';
import { queryString, useResolvedRecordQuery, filePreviewOpener } from './lib/route-query';
import { documentsApi } from './api/documents';
import { strainRecordOpener } from './lib/strain-record';
import { useSensorHistoryRoute, sensorHistoryOpener } from './lib/sensor-history-route';
import AppBreadcrumb from './components/AppBreadcrumb.vue';
import BrandMark from './components/BrandMark.vue';
import { strainsApi } from './api/strains';
import { applyLifecycle, resetLifecycle } from './lib/lifecycle';
import { computed, defineAsyncComponent, provide, nextTick, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { NButton as Button } from 'naive-ui';
import Message from './components/AppMessage.vue';
import { NSpin as ProgressSpinner } from 'naive-ui';
import { applyBranding, siteBranding, oidcProviderName } from './lib/branding';
import { instanceSettingsApi } from './api/instanceSettings';
import { applyDisplaySettings, resetDisplaySettings } from './lib/date-time';
import { ApiError } from './api/auth';
import type { PlantListScope } from './api/plants';
import type { DashboardModule } from './api/dashboard';
import AppAvailability from './components/AppAvailability.vue';
import FormDialog from './components/FormDialog.vue';
import PageSkeleton from './components/PageSkeleton.vue';
import QuickAccess from './components/QuickAccess.vue';
import AppNavigation from './components/AppNavigation.vue';
import LanguagePicker from './components/LanguagePicker.vue';
import WorkspaceTabs from './components/WorkspaceTabs.vue';
import WorkspaceSectionTabs from './components/WorkspaceSectionTabs.vue';
import UserManagementTabs from './components/UserManagementTabs.vue';
import type { AppPanel } from './navigation';
import { useAppSession } from './lib/app-session';
import { useWorkspaceNavigation } from './lib/workspace-navigation';
const route = useRoute(); const router = useRouter();
const panel = ref<AppPanel>('home');
const homeSiteId = ref<string | null>(null);
const showInstallationHelp = ref(false);
function restoreInstallationHelpFocus() {
 const selector = window.matchMedia('(max-width: 1000px)').matches ? '.menu-trigger' : '#navigation-install-help';
 document.querySelector<HTMLButtonElement>(selector)?.focus();
}
const mainContent = ref<HTMLElement | null>(null);
function viewFlag(name: AppPanel) { return computed({ get: () => panel.value === name, set: (value: boolean) => { if (value) navigate(name); else if (panel.value === name) navigate('home'); } }); }
const showPlants = viewFlag('plants');
const showCatalog = viewFlag('catalog');
const showSourceDiagnostics = viewFlag('sources');
const showHttpIngestion = viewFlag('http');
const showMqtt = viewFlag('mqtt');
const showAccessProfiles = viewFlag('profiles');
const showUsers = viewFlag('users');
const showLocations = viewFlag('locations');
const showAssets = viewFlag('assets');
const showEvents = viewFlag('events');
const showDocuments = viewFlag('documents');
const showInventory = viewFlag('inventory');
const showMeasurements = viewFlag('measurements');
const showAlerts = viewFlag('alerts');
const showDashboard = viewFlag('overview');
const showNotifications = viewFlag('notifications');
const showAccountSecurity = viewFlag('security');
function workspacePage<T extends import('vue').Component>(loader: () => Promise<{ default: T }>) {
 return defineAsyncComponent<T>({ loader, loadingComponent: PageSkeleton, errorComponent: PageSkeleton, delay: 200 });
}
const InstanceSettings = workspacePage(() => import('./pages/administration/InstanceSettings.vue'));
const BluetoothIntegration = workspacePage(() => import('./pages/integrations/BluetoothIntegration.vue'));
const PlantDashboard = workspacePage(() => import('./pages/dashboard/PlantDashboard.vue'));
const SignInPanel = defineAsyncComponent(() => import('./pages/auth/SignInPanel.vue'));
const PasswordRecovery = defineAsyncComponent(() => import('./pages/auth/PasswordRecovery.vue'));
const AccountActivation = defineAsyncComponent(() => import('./pages/auth/AccountActivation.vue'));
const LightMeter = workspacePage(() => import('./pages/tools/LightMeter.vue'));
const TrichomeLab = workspacePage(() => import('./pages/culture/TrichomeLab.vue'));
const PlantRegistry = workspacePage(() => import('./pages/culture/PlantRegistry.vue'));
const StrainCatalog = workspacePage(() => import('./pages/culture/StrainCatalog.vue'));
const SourceDiagnostics = workspacePage(() => import('./pages/integrations/SourceDiagnostics.vue'));
const HttpIngestion = workspacePage(() => import('./pages/integrations/HttpIngestion.vue'));
const MqttSources = workspacePage(() => import('./pages/integrations/MqttSources.vue'));
const AccessProfiles = workspacePage(() => import('./pages/administration/AccessProfiles.vue'));
const NotificationPreferences = workspacePage(() => import('./pages/account/NotificationPreferences.vue'));
const AccountProfile = workspacePage(() => import('./pages/account/AccountProfile.vue'));
const MobilePairingConfirmation = workspacePage(() => import('./pages/account/MobilePairingConfirmation.vue'));
const AccountSecurity = workspacePage(() => import('./pages/account/AccountSecurity.vue'));
const accountProfile = ref<InstanceType<typeof AccountProfile> | null>(null);
const accountSecurity = ref<InstanceType<typeof AccountSecurity> | null>(null);
const notificationPreferences = ref<InstanceType<typeof NotificationPreferences> | null>(null);
const InstallationDashboard = workspacePage(() => import('./pages/culture/InstallationDashboard.vue'));
const MonitoringAlerts = workspacePage(() => import('./pages/monitoring/MonitoringAlerts.vue'));
const MeasurementWorkspace = workspacePage(() => import('./pages/monitoring/MeasurementWorkspace.vue'));
const MeasurementBoard = workspacePage(() => import('./pages/integrations/MeasurementBoard.vue'));
const InventoryRegistry = workspacePage(() => import('./pages/administration/InventoryRegistry.vue'));
const DocumentLibrary = workspacePage(() => import('./pages/administration/DocumentLibrary.vue'));
const EventJournal = workspacePage(() => import('./pages/monitoring/EventJournal.vue'));
const AssetRegistry = workspacePage(() => import('./pages/monitoring/AssetRegistry.vue'));
const LocationExplorer = workspacePage(() => import('./pages/culture/LocationExplorer.vue'));
const UserAdministration = workspacePage(() => import('./pages/administration/UserAdministration.vue'));
const SensorHistory = defineAsyncComponent(() => import('./components/SensorHistory.vue'));
const FilePreview = defineAsyncComponent(() => import('./components/FilePreview.vue'));

const { t, locale, mergeLocaleMessage } = useI18n();
mergeLocaleMessage('en', { emailChange: emailChangeEn }); mergeLocaleMessage('fr', { emailChange: emailChangeFr });
mergeLocaleMessage('en', { accountActivation: activationEn }); mergeLocaleMessage('fr', { accountActivation: activationFr });
watch(() => siteBranding.value.siteTitle, title => { document.title = title; }, { immediate: true });
onMounted(async () => { try { applyBranding(await instanceSettingsApi.branding()); } catch { /* Keep default branding if unavailable. */ } });
watch(locale, value => { document.documentElement.lang = value; }, { immediate: true });
const {
  signIn, mode, user, busy, error, startupScreen, load, showError, accessLost, leaveForbiddenRoute,
  oidcEnabled, passkeysAvailable, oidcNotice,
  linkOidc, confirmOfflineLogout, requestLogout, logout,
  accountSecured, userUpdated, sessionRevoked, mobilePairingCode,
  showActivation, activationToken, activationGeneration, activationEmail, activationCreated,
  confirmationPurpose, emailChangeSuccess, closeActivation, activated,
  showRecovery, recoveryGeneration, recoveryToken, closeRecovery, passwordRecovered,
} = useAppSession(panel, homeSiteId);
const { workspaces, navigation, activeWorkspace, breadcrumb, allowedPanels, canManage } = useWorkspaceNavigation(user, panel);
const workspaceVisible = computed(() => mode.value === 'account' && !showRecovery.value && !showActivation.value);
const feedback = useFeedback();
watch(() => user.value?.id, () => feedback.clear());
provide(insightPreferenceScope, computed(() => user.value?.id ?? 'anonymous'));
const loadingDisplay = ref(false);
let displaySettingsSequence = 0;
watch(() => user.value?.id, async id => {
 const current = ++displaySettingsSequence; resetDisplaySettings(); resetLifecycle();
 loadingDisplay.value = !!id;
 if (!id) return;
 try { await Promise.all([instanceSettingsApi.get().then(settings => { if (current === displaySettingsSequence) applyDisplaySettings(settings); })
  .finally(() => { if (current === displaySettingsSequence) loadingDisplay.value = false; }), strainsApi.settings().then(settings => { if (current === displaySettingsSequence) applyLifecycle(settings.stages, settings.icons); })]); }
 catch (cause) { if (current === displaySettingsSequence && cause instanceof ApiError && cause.status === 401) accessLost(cause); }
});
watch([() => route.fullPath, mode, () => [...allowedPanels.value].join(',')], () => {
 if (mode.value !== 'account' || showRecovery.value) return;
 const requested = route.meta.panel as AppPanel;
 const administrativeSettings = route.path === settingsTabs.data || tabAtPath(connectionTabs, route.path) !== undefined;
 if (!allowedPanels.value.has(requested) || (administrativeSettings && !canManage('administration.view'))) {
  showError(new ApiError(403, 'auth.errors.forbidden'));
  void leaveForbiddenRoute();
  return;
 }
 panel.value = requested;
 if (requested === 'home' && queryString(route.query.site)) homeSiteId.value = queryString(route.query.site);
}, { immediate: true });

const plantHistory = useSensorHistoryRoute(cause => {
 if (cause instanceof ApiError && [401, 403].includes(cause.status)) void accessLost(cause);
 else showError(cause);
}, { enabled: () => mode.value === 'account' && !['measurements', 'ha', 'homebridge', 'sources'].includes(panel.value) });
provide(sensorHistoryOpener, plantHistory.open);
const linkedStrainId = ref('');
let linkedStrainTrigger: HTMLElement | null = null;
provide(strainRecordOpener, (id, trigger) => { linkedStrainTrigger = trigger; linkedStrainId.value = id; });
function closeLinkedStrain() {
 linkedStrainId.value = '';
 void nextTick(() => { if (linkedStrainTrigger?.isConnected) linkedStrainTrigger.focus(); });
}
watch(() => [mode.value, panel.value, user.value?.id], () => { linkedStrainId.value = ''; });
const attachmentPreview = useResolvedRecordQuery('file', documentsApi.show, cause => { if (cause instanceof ApiError && [401, 403].includes(cause.status)) void accessLost(cause); else showError(cause); }, { enabled: () => mode.value === 'account' && panel.value !== 'documents' });
provide(filePreviewOpener, file => { void attachmentPreview.open(file.id); });

function navigate(value: AppPanel, focusContent = true, query: LocationQueryRaw = {}) {
 const target = value === 'sensors' ? 'assets' : value;
 if (!allowedPanels.value.has(target)) return;

 void router.push({ path: value === 'sensors' ? hardwareTabs.channels : panelPaths[target], query: target === 'home' && homeSiteId.value ? { site: homeSiteId.value, ...query } : query }).then(() => {
  if (focusContent) void nextTick(() => mainContent.value?.focus());
 });
}
function openAbout() {
 void router.push(settingsTabs.about).then(() => nextTick(() => mainContent.value?.focus()));
}
function homeSiteChanged(id: string | null) {
 homeSiteId.value = id;
 if (route.path === panelPaths.home && panel.value === 'home' && id && !queryString(route.query.site)) void router.replace({ path: '/', query: { ...route.query, site: id } });
}

function browseDashboardPlants(scope: PlantListScope) { navigate('plants', true, { location: scope.location.id, locationType: scope.location.type, status: scope.status, phase: scope.phase }); }

function openSourceReadings(sensorId: string) { navigate('measurements', true, { sensor: sensorId }); }

function openDashboardModule(module: DashboardModule) { navigate(module); }

watch(() => mode.value, value => { if (value !== 'account') showInstallationHelp.value = false; });
</script>

<template><div class="app-shell" :class="{ authenticated: workspaceVisible && user, 'startup-screen': startupScreen, 'public-screen': !startupScreen && (mode !== 'account' || showRecovery || showActivation) }"><a class="skip-link" href="#main-content">{{ t('navigation.skip') }}</a>
    <AppNavigation :user-id="user?.id ?? ''" @access-lost="accessLost($event, false)" v-if="workspaceVisible && user" :active="activeWorkspace?.id === 'profile' ? 'account' : panel" :groups="navigation" :name="user.name" :avatar-url="user.avatarUrl" :busy="busy" @select="navigate" @logout="requestLogout" @installation-help="showInstallationHelp = true">
      <template #default="{ close }"><QuickAccess @opened="close" :key="user.id" :account="user.id" :workspaces="workspaces" :active="panel" :disabled="busy" @select="navigate" /></template>
    </AppNavigation>
    <header v-if="!startupScreen" class="app-header"><div v-if="workspaceVisible && user" id="header-navigation" class="header-menu" /><div class="header-context"><div class="header-brand"><h1><button v-if="workspaceVisible && user" type="button" class="home-title" :aria-label="siteBranding.siteTitle" data-testid="header-home" :disabled="busy" @click="navigate('home')"><BrandMark /><span class="brand-copy"><span class="site-title">{{ siteBranding.siteTitle }}</span><small v-if="siteBranding.siteSubtitle" class="site-subtitle">{{ siteBranding.siteSubtitle }}</small></span></button><span v-else class="custom-brand"><BrandMark /><span class="site-title">{{ siteBranding.siteTitle }}</span></span></h1><small v-if="siteBranding.siteSubtitle && (mode !== 'account' || !user || showRecovery || showActivation)" class="site-subtitle">{{ siteBranding.siteSubtitle }}</small></div><AppBreadcrumb v-if="workspaceVisible && user" :items="breadcrumb" @select="navigate" /></div></header>
    <main id="main-content" ref="mainContent" tabindex="-1" :class="{ 'wide-main': workspaceVisible }"><Message v-if="emailChangeSuccess && !showActivation" closable type="success" role="status">{{ t('emailChange.success') }}</Message>
      <Message v-if="mode === 'account' && oidcNotice" closable type="success">{{ t('auth.oidcLinkSuccess', { provider: oidcProviderName }) }}</Message>
      <Message v-if="mode === 'account' && panel !== 'account' && error" closable type="error" role="alert">{{ t(error, { provider: oidcProviderName }) }}</Message>
      <OfflineSyncNotice v-if="mode === 'account' && panel !== 'security' && !showRecovery && !showActivation" />
      <div class="workspace-frame" :class="{ 'module-workspace profile-workspace': workspaceVisible && activeWorkspace?.id === 'profile' }"><WorkspaceTabs :key="activeWorkspace?.id" v-if="workspaceVisible && user && activeWorkspace" :workspace="activeWorkspace" :active="panel" :show-tabs="activeWorkspace.id === 'profile'" :show-subpanels="!['users', 'profiles', 'mqtt', 'http', 'sources', 'instanceSettings', 'cycleSettings', 'catalogs', 'notifications'].includes(panel)" @select="navigate($event, false)"><template v-if="activeWorkspace.id === 'profile'" #actions><template v-if="panel === 'account' && accountProfile"><Button v-if="oidcEnabled && !user.oidcLinked" type="default" :loading="busy" @click="linkOidc" :aria-label="t('auth.oidcLink', { provider: oidcProviderName })" :title="t('auth.oidcLink', { provider: oidcProviderName })" class="list-action-button"><template #icon><AppIcon name="plug" /></template></Button>
         <ListActionButton icon="edit" :label="t('accountProfile.edit')" :disabled="busy" @click="accountProfile.edit()" /></template>
        <ListActionButton v-else-if="panel === 'security'" icon="refresh" :label="t('actions.refresh')" :loading="accountSecurity?.loading" :disabled="!accountSecurity || accountSecurity.busy" @click="accountSecurity?.reload()" />
        <ListActionButton v-else-if="panel === 'accountNotifications'" icon="refresh" :label="t('notifications.reload')" :disabled="!notificationPreferences || notificationPreferences.busy" @click="notificationPreferences?.reload()" /></template></WorkspaceTabs>
      <div id="workspace-content" :class="{ 'workspace-pages': workspaceVisible }" tabindex="-1"
       :role="workspaceVisible && activeWorkspace ? (activeWorkspace.id === 'profile' ? 'tabpanel' : 'region') : undefined"
       :aria-label="workspaceVisible && activeWorkspace && activeWorkspace.id !== 'profile' ? t(activeWorkspace.label) : undefined"
       :aria-labelledby="workspaceVisible && activeWorkspace?.id === 'profile' ? `workspace-tab-${panel}` : undefined">
       <AccountActivation v-if="showActivation" :key="activationGeneration" :token="activationToken" :purpose="confirmationPurpose" :email="activationEmail" :newly-created="activationCreated" @close="closeActivation" @completed="activated" />
      <PasswordRecovery v-else-if="showRecovery" :key="recoveryGeneration" :token="recoveryToken" @discard-token="recoveryToken = ''" @close="closeRecovery" @completed="passwordRecovered" />
      <section v-else-if="startupScreen" class="startup-card" :aria-busy="mode === 'loading'" data-testid="startup-screen"><BrandMark /><span class="startup-brand">{{ siteBranding.siteTitle }}</span>
       <ProgressSpinner v-if="mode === 'loading'" class="startup-spinner" aria-hidden="true" :stroke-width="3"></ProgressSpinner>
       <h2 :role="mode === 'loading' ? 'status' : undefined">{{ t(mode === 'loading' ? 'auth.loading' : 'auth.connectionTitle') }}</h2>
       <p :role="mode === 'error' ? 'alert' : undefined">{{ t(mode === 'loading' ? 'auth.loadingHelp' : error || 'auth.errors.requestFailed') }}</p>
       <Button v-if="mode === 'error'" :aria-label="t('auth.retry')" @click="load" type="primary"><template #icon><AppIcon name="refresh" /></template><span>{{ t('actions.retry') }}</span></Button></section>
      <PageSkeleton v-else-if="loadingDisplay" />
      <PlantDashboard v-else-if="mode === 'account' && user && panel === 'home'" :initial-site-id="homeSiteId" :can-manage="canManage('plants.manage')" @site-changed="homeSiteChanged" @browse-plants="browseDashboardPlants" @access-lost="accessLost" />
      <LightMeter v-else-if="mode === 'account' && user && panel === 'lightMeter'" :key="user.id" />
      <TrichomeLab v-else-if="mode === 'account' && user && panel === 'trichomes'" :key="user.id" @access-lost="accessLost" />
      <PlantRegistry embedded :key="[route.query.locationType, route.query.location].join(':')" v-else-if="showPlants && mode === 'account' && user" :can-manage="canManage('plants.manage')" @close="showPlants = false" @access-lost="accessLost" />
      <InstanceSettings v-else-if="(['instanceSettings', 'cycleSettings', 'catalogs'].includes(panel) || showNotifications) && mode === 'account' && user" :can-administer="user.permissions.includes('administration.view')" @access-lost="accessLost" />
      <StrainCatalog :can-manage-strains="canManage('strains.manage')" :can-manage-plants="canManage('plants.manage')" embedded v-else-if="showCatalog && mode === 'account' && user" :key="panel" @close="navigate('home')" @access-lost="accessLost" />
      <BluetoothIntegration v-else-if="panel === 'bluetooth' && mode === 'account' && user" :can-discover="user.locationAccess == null" @access-lost="accessLost" />
      <MeasurementBoard embedded provider="homebridge" v-else-if="panel === 'homebridge' && mode === 'account' && user" :can-manage="canManage('integrations.manage')" :can-discover="user.locationAccess == null" @readings="openSourceReadings" @access-lost="accessLost" />
      <SourceDiagnostics embedded v-else-if="showSourceDiagnostics && mode === 'account' && user" @close="showSourceDiagnostics = false" @readings="openSourceReadings" @access-lost="accessLost" />
      <MqttSources embedded v-else-if="showMqtt && mode === 'account' && user" @close="showMqtt = false" @access-lost="accessLost"><template #navigation><WorkspaceSectionTabs v-if="activeWorkspace" :workspace="activeWorkspace" :active="panel" @select="navigate($event, false)" /></template></MqttSources>
      <HttpIngestion embedded v-else-if="showHttpIngestion && mode === 'account' && user" @close="showHttpIngestion = false" @access-lost="accessLost"><template #navigation><WorkspaceSectionTabs v-if="activeWorkspace" :workspace="activeWorkspace" :active="panel" @select="navigate($event, false)" /></template></HttpIngestion>
      <AccessProfiles embedded v-else-if="showAccessProfiles && mode === 'account' && user" @close="showAccessProfiles = false" @access-lost="accessLost"><template #navigation><UserManagementTabs active="profiles" @select="navigate($event, false)" /></template></AccessProfiles>
      <NotificationPreferences ref="notificationPreferences" v-else-if="panel === 'accountNotifications' && mode === 'account' && user" @access-lost="accessLost" />
      <AccountSecurity ref="accountSecurity" v-else-if="showAccountSecurity && mode === 'account' && user" :oidc-linked="user.oidcLinked" :email="user.email" :passkeys-available="passkeysAvailable" @secured="accountSecured" @access-lost="accessLost" />
      <InstallationDashboard embedded :can-manage="canManage('plants.manage')" :can-manage-integrations="canManage('integrations.manage')" v-else-if="showDashboard && mode === 'account' && user" @close="showDashboard = false" @open="openDashboardModule" @access-lost="accessLost" />
      <MonitoringAlerts embedded v-else-if="showAlerts && mode === 'account' && user" :can-manage="canManage('alerts.manage')" @close="showAlerts = false" @access-lost="accessLost" />
      <MeasurementWorkspace embedded v-else-if="showMeasurements && mode === 'account' && user" @close="showMeasurements = false" @access-lost="accessLost" />
      <MeasurementBoard embedded v-else-if="panel === 'ha' && mode === 'account' && user" :can-manage="panel === 'ha' && canManage('integrations.manage')" :can-discover="user.locationAccess == null" @readings="openSourceReadings" @close="showMeasurements = false" @access-lost="accessLost" />
      <InventoryRegistry embedded v-else-if="showInventory && mode === 'account' && user" :can-manage="canManage('inventory.manage') && user.locationAccess == null" @close="showInventory = false" @access-lost="accessLost" />
      <DocumentLibrary embedded v-else-if="showDocuments && mode === 'account' && user" @close="showDocuments = false" @access-lost="accessLost" />
      <EventJournal embedded v-else-if="showEvents && mode === 'account' && user" @close="showEvents = false" @access-lost="accessLost" />
      <AssetRegistry embedded v-else-if="showAssets && mode === 'account' && user" :can-manage="canManage('assets.manage')" :can-configure-power="canManage('integrations.manage') && !user.locationAccess" :can-manage-sensors="canManage('sensors.manage')" @close="showAssets = false" @access-lost="accessLost" />
      <LocationExplorer embedded :can-manage-hardware="canManage('assets.manage')" v-else-if="showLocations && mode === 'account' && user" :can-manage="canManage('locations.manage')" :can-create-site="user.locationAccess == null" @close="showLocations = false" @access-lost="accessLost" />
      <UserAdministration embedded v-else-if="showUsers && mode === 'account' && user" :current-user="user" @close="showUsers = false" @updated="userUpdated" @session-revoked="sessionRevoked" @access-lost="accessLost"><template #navigation><UserManagementTabs active="users" @select="navigate($event, false)" /></template></UserAdministration>
      <AccountProfile :section="panel === 'accountPreferences' ? 'preferences' : panel === 'accountAccess' ? 'access' : 'profile'" ref="accountProfile" v-else-if="mode === 'account' && user" :user="user" :oidc-enabled="oidcEnabled" :busy="busy" :error="error" @updated="user = $event" @access-lost="accessLost" />
      <SignInPanel v-else :session="signIn" /></div></div></main>
    <FormDialog v-if="confirmOfflineLogout" :visible="true" icon="logout" size="compact"
      :title="t('offlineJournal.logout')" :close-label="t('actions.cancel')" @update:visible="!$event && (confirmOfflineLogout = false)">
      <p>{{ t('offlineJournal.logoutHelp') }}</p>
      <template #footer><Button type="error" @click="logout">{{ t('offlineJournal.logout') }}</Button></template>
    </FormDialog>
    <MobilePairingConfirmation v-if="mode === 'account' && user && mobilePairingCode && !showRecovery && !showActivation" :key="mobilePairingCode" :code="mobilePairingCode" :email="user.email" @close="mobilePairingCode = ''" />
    <SensorHistory v-if="mode === 'account' && plantHistory.sensor.value" :sensor-id="plantHistory.sensor.value.id" :name="plantHistory.sensor.value.name" @close="plantHistory.close" @access-lost="accessLost" />
    <StrainCatalog v-if="mode === 'account' && user && linkedStrainId" :key="linkedStrainId" detail-only :initial-strain-id="linkedStrainId" :can-manage-strains="canManage('strains.manage')" :can-manage-plants="canManage('plants.manage')" @close="closeLinkedStrain" @access-lost="linkedStrainId = ''; accessLost($event)" />
    <FilePreview v-if="mode === 'account' && attachmentPreview.record.value" :file="attachmentPreview.record.value" @close="attachmentPreview.close()" @access-lost="accessLost" />
    <LanguagePicker v-if="!startupScreen && (mode !== 'account' || showRecovery || showActivation)" class="auth-language" />
    <AppAvailability v-if="!startupScreen" :menu-help="workspaceVisible" :help-open="showInstallationHelp" @close="showInstallationHelp = false" @closed="restoreInstallationHelpFocus" /><AppFooter v-if="!startupScreen" :name="siteBranding.siteTitle" :check-updates="mode === 'account' && !!user && !showRecovery && !showActivation" @open-about="openAbout" />
    <BackToTop v-if="workspaceVisible && user" :focus-target="mainContent" />
</div></template>

<style>
.home-title { max-width: 100%; min-width: 0; display: inline-flex; align-items: flex-start; gap: var(--space-2); text-align: left; border: 0; padding: 0; color: inherit; background: transparent; font: inherit; letter-spacing: inherit; cursor: pointer; }.home-title .brand-mark { width: var(--app-control-height); height: var(--app-control-height); border: 1px solid var(--theme-border); border-radius: .65rem; padding: var(--space-1); }.home-title:focus-visible { outline: 2px solid var(--theme-focus, #648752); outline-offset: 4px; border-radius: .2rem; }
.header-menu { display: none; }
.brand-copy { display: flex; flex-direction: column; justify-content: center; gap: var(--space-0-5); min-width: 0; min-height: var(--app-control-height); }
.site-title { min-width: 0; overflow-wrap: anywhere; }
.custom-brand { max-width: 100%; display: inline-flex; align-items: center; gap: var(--space-3); }

* { box-sizing: border-box; }
body { margin: 0; font-family: system-ui, sans-serif; background: var(--theme-subtle, #f1f6f3); color: var(--theme-text, #17372b); }
.app-shell { min-height: 100vh; }
.app-header { max-width: 72rem; padding: var(--space-6) var(--space-8); margin: auto; display: flex; justify-content: space-between; align-items: center; gap: var(--ui-grid-gap); }
.app-header h1 { font-size: 1.25rem; letter-spacing: -0.04em; margin: 0; }
.language-picker { display: flex; align-items: center; gap: var(--space-2); font-size: 0.875rem; }
.language-picker select { padding: var(--space-2); border: 1px solid var(--theme-border, #c1d3c8); border-radius: 0.5rem; color: inherit; background: transparent; }
main { max-width: 31rem; margin: var(--ui-content-gap) auto; padding: 0 var(--space-4) 3rem; }
main.wide-main { max-width: 72rem; }
.auth-language { margin: 0 auto var(--ui-content-gap); width: min(100% - 2rem, 26rem); }
.auth-card { padding: var(--space-3); box-shadow: 0 1rem 4rem color-mix(in srgb, var(--theme-shadow) 5%, transparent); }
.auth-card h2 { margin: 0; font-size: 1.6rem; letter-spacing: -0.035em; }
.auth-card .n-card-header__extra p { margin: var(--space-2) 0 var(--space-3); line-height: 1.6; }
.field { display: flex; flex-direction: column; gap: var(--space-2); margin: var(--ui-content-gap) 0; }
.field label { font-size: 0.875rem; font-weight: 600; }
.field small { line-height: 1.5; font-size: 0.8rem; }
.field-error { color: var(--theme-danger); }
.form-message { margin-bottom: var(--ui-content-gap); }
.submit-button { width: 100%; margin-top: var(--space-2); }
.oidc-login { display: flex; align-items: center; justify-content: center; gap: var(--space-2); text-align: center; padding: var(--space-3); border-radius: 0.5rem; background: var(--theme-subtle, #e3f2e9); color: var(--theme-success, #1d5b3a); font-weight: 600; text-decoration: none; }

.oidc-login:focus-visible { outline: 2px solid currentColor; outline-offset: 3px; }

@media (max-width: 480px) { .app-header { padding: var(--space-5) var(--space-4); flex-wrap: wrap; } main { margin-top: var(--ui-content-gap); } }



.app-shell.authenticated { display: flex; flex-direction: column; padding-left: 16rem; background: var(--app-canvas); }
.authenticated .app-header { width: 100%; margin: 0 auto; max-width: 88rem; padding: var(--space-6) var(--space-10) var(--space-4); }
.authenticated .app-header h1 { font-size: .9rem; letter-spacing: -.025em; color: var(--theme-muted, #63745f); font-weight: 550; }
.authenticated main.wide-main { flex: 1; width: 100%; max-width: 88rem; padding: 0 var(--space-10) 3rem; margin: var(--ui-content-gap) auto 0; }
.authenticated .app-footer { max-width: 88rem; margin: 0 auto; padding: 0 var(--space-10) var(--space-4); }
.authenticated .app-availability { max-width: 88rem; padding: 0 var(--space-10); }
main:focus { outline: none; }.skip-link { position: fixed; left: 1rem; top: -5rem; z-index: 100; background: var(--theme-brand, #173e32); color: var(--theme-accent-text); padding: var(--space-3) var(--space-4); border-radius: .5rem; }.skip-link:focus { top: .5rem; }
@media (max-width: 1000px) { .authenticated .app-footer { padding-inline: var(--space-4); }.app-shell.authenticated { padding-left: 0; }.authenticated .app-header { padding: var(--space-4); align-items: flex-start; }.header-menu { display: flex; flex: 0 0 var(--app-control-height); }.authenticated main.wide-main { padding: 0 var(--space-4) var(--space-8); margin-top: var(--ui-content-gap); }.authenticated .app-availability { padding: 0 var(--space-4); }.authenticated .language-picker label { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }.authenticated .app-header { flex-wrap: nowrap; }.authenticated .app-header h1 { min-width: 0; overflow-wrap: anywhere; } }

.header-brand { min-width: 0; overflow-wrap: anywhere; }.header-brand h1 { margin: 0; }.site-subtitle { display: block; color: var(--theme-muted, #63745e); font-size: .75rem; line-height: 1.45; margin-top: var(--space-1); }.header-context { min-width: 0; width: 100%; display: flex; flex-wrap: wrap; gap: var(--space-2) var(--ui-grid-gap); align-items: center; }.header-brand { flex: 0 1 auto; }.header-context > .app-breadcrumb { flex: 1 1 18rem; }
.authenticated .header-context { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-1); flex: 1; }
.authenticated .header-brand { max-width: min(100%, 28rem); }
.authenticated .site-title { font-size: 1rem; font-weight: 650; line-height: 1.3; color: var(--theme-text); }
.authenticated .site-subtitle { margin: 0; font-size: .72rem; font-weight: 400; line-height: 1.45; letter-spacing: 0; text-wrap: pretty; }


.app-shell.startup-screen { display: grid; place-items: center; padding: var(--space-5); min-height: 100svh; background: radial-gradient(ellipse at top, var(--theme-surface), var(--theme-subtle)); }
.startup-screen main { width: 100%; max-width: 25rem; margin: 0; padding: 0; }
.startup-card { display: flex; align-items: center; flex-direction: column; gap: var(--space-3); padding: var(--space-8) var(--space-6); border: 1px solid var(--theme-border); border-radius: 1.25rem; background: var(--theme-surface); box-shadow: 0 .75rem 3rem color-mix(in srgb, var(--theme-shadow) 3%, transparent); text-align: center; }
.startup-card .brand-mark { width: 3.5rem; height: 3.5rem; padding: var(--space-1-5); }
.startup-brand { font-size: .8rem; font-weight: 600; color: var(--theme-muted); }
.startup-card h2 { font-size: 1.05rem; letter-spacing: -.025em; margin: 0; }
.startup-card p { margin: 0; font-size: .8rem; color: var(--theme-muted); line-height: 1.6; }
.startup-card .startup-spinner { width: 1.75rem; height: 1.75rem; margin: var(--space-1-5) 0; }
.startup-card .startup-spinner circle { stroke: var(--theme-accent-fill); animation: none; }
@media (prefers-reduced-motion: reduce) { .startup-card .startup-spinner, .startup-card .startup-spinner * { animation: none; } }


.app-shell.public-screen { display: grid; grid-template-columns: minmax(0, 25rem); justify-content: center; align-content: center; gap: var(--ui-grid-gap); min-height: 100svh; padding: var(--space-8) var(--space-4); background: radial-gradient(ellipse at top, var(--theme-surface), var(--theme-subtle)); }
.public-screen .app-header { width: 100%; margin: 0 0 var(--space-1-5); padding: 0; justify-content: center; text-align: center; }
.public-screen .header-context { justify-content: center; }
.public-screen .custom-brand { gap: var(--space-3); font-size: 1.2rem; letter-spacing: -.035em; }
.public-screen .custom-brand .brand-mark { width: 3rem; height: 3rem; padding: var(--space-1-5); }
.public-screen .site-subtitle { max-width: 23rem; font-size: .72rem; }
.public-screen main { width: 100%; max-width: none; padding: 0; margin: 0; }
.public-screen .auth-card { padding: 0; border: 1px solid var(--theme-border); border-radius: 1.1rem; background: var(--theme-surface); box-shadow: 0 .75rem 3rem color-mix(in srgb, var(--theme-shadow) 3%, transparent); }
.public-screen .auth-card .n-card__content { padding: var(--space-6); gap: var(--space-3); }
.public-screen .auth-card h2 { font-size: 1.15rem; line-height: 1.4; }
.public-screen .auth-card .n-card-header__extra { font-size: .8rem; color: var(--theme-muted); }
.public-screen .auth-card .n-card-header__extra p { margin: 0; line-height: 1.6; }
.public-screen .field { gap: var(--space-1-5); margin: var(--ui-content-gap) 0; }
.public-screen .field label { font-size: .76rem; font-weight: 550; }
.public-screen .field .n-input { width: 100%; min-height: var(--app-control-height); font-size: .84rem; }
.public-screen .field .n-input__input-el { height: var(--n-height); line-height: var(--n-height) !important; }
.public-screen .field .n-input__border { border-color: color-mix(in srgb, var(--theme-muted) 75%, var(--theme-surface)); }
.public-screen .submit-button, .public-screen .oidc-login { min-height: 2.65rem; font-size: .8rem; border-radius: .6rem; }
.public-screen .oidc-login { padding: var(--space-3); margin-top: var(--space-1); border: 1px solid var(--theme-border); font-weight: 550; }
.public-screen .login-options { display: grid; gap: var(--ui-grid-gap); margin-top: var(--space-3); }
.public-screen .auth-links { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); }
.public-screen .auth-option-link { margin: 0; padding: 0; min-height: 0; font-size: .74rem; line-height: 1.4; color: var(--theme-muted); }
.public-screen .forgot-password-link { margin-left: auto; }
.public-screen .auth-divider { width: 100%; height: 0; margin: 0; border: 0; border-top: 1px solid var(--theme-border); }
.public-screen .login-options .oidc-login { margin: 0; }
.public-screen .recovery-link { display: flex; margin: var(--space-3) auto 0; padding: var(--space-1); font-size: .74rem; color: var(--theme-muted); }
.public-screen .auth-language { display: flex; align-items: center; justify-content: space-between; gap: var(--ui-grid-gap); margin: 0; padding: 0 var(--space-1-5); width: 100%; max-width: none; }
.public-screen .auth-language label { margin: 0; font-size: .72rem; color: var(--theme-muted); }
.public-screen .auth-language > :last-child { width: 10rem; max-width: 65%; }
.public-screen .app-availability { width: 100%; margin: 0; padding: 0 var(--space-1-5); color: var(--theme-muted); }
.public-screen .app-availability .installation { font-size: .72rem; }
.public-screen .app-availability details { padding: 0; }
.public-screen .app-availability details p { font-size: .74rem; }
@media (max-width: 480px) { .app-shell.public-screen { padding: var(--space-6) var(--space-4); gap: var(--ui-grid-gap); }.public-screen .auth-card .n-card__content { padding: var(--space-5); } }
@media (max-width: 700px) {
 .app-shell.authenticated { padding-bottom: calc(3.9rem + env(safe-area-inset-bottom)); }
 .app-shell.authenticated .back-to-top { inset-block-end: calc(4.9rem + env(safe-area-inset-bottom)); }
 html:has(.app-shell.authenticated) { scroll-padding-bottom: calc(4rem + env(safe-area-inset-bottom)); }
}
@media (prefers-reduced-motion: no-preference) {
 .workspace-pages > :is(section, article), .n-modal .dialog-body { animation: content-in .15s ease-out; }
 @keyframes content-in { from { opacity: .65; } }
}
</style>
