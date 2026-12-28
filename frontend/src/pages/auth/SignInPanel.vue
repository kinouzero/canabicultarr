<script setup lang="ts">
import { NButton as Button, NCard as Card, NInput } from 'naive-ui';
import { useI18n } from 'vue-i18n';
import AppIcon from '../../components/AppIcon.vue';
import Message from '../../components/AppMessage.vue';
import OidcProviderIcon from '../../components/OidcProviderIcon.vue';
import PageTitle from '../../components/PageTitle.vue';
import type { useAppSession } from '../../lib/app-session';
import { siteBranding, oidcProviderName } from '../../lib/branding';

const props = defineProps<{ session: ReturnType<typeof useAppSession>['signIn'] }>();
const { t } = useI18n({ useScope: 'global' });
const {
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
} = props.session;
</script>

<template>
  <Card class="auth-card"
    ><template #header
      ><div class="card-heading-block">
        <PageTitle :icon="mode === 'setup' ? 'settings' : mode === 'register' ? 'userPlus' : 'login'">{{
          t(mode === 'setup' ? 'auth.setupTitle' : mode === 'register' ? 'auth.registerTitle' : 'auth.loginTitle')
        }}</PageTitle>
        <div class="card-subtitle">
          <p v-if="mode === 'setup'">{{ t('auth.setupDescription') }}</p>
          <p v-else-if="mode === 'register'">{{ t('auth.registerDescription') }}</p>
          <p v-else-if="mode === 'login'">{{ t('auth.loginDescription') }}</p>
        </div>
      </div></template
    >

    <template #default
      ><Message v-if="activationSuccess && mode === 'login'" closable type="success" role="status">{{
        t('accountActivation.success')
      }}</Message>
      <Message v-if="recoveryNotice && mode === 'login'" closable type="success" role="status">{{
        t('passwordRecovery.success')
      }}</Message>
      <Message v-if="securityNotice && mode === 'login'" closable type="success" role="status">{{
        t(`accountSecurity.${securityNotice}`)
      }}</Message>
      <Message closable v-if="error" type="error" class="form-message" role="alert">{{
        t(error, { provider: oidcProviderName })
      }}</Message>
      <form
        v-if="mode === 'setup' || mode === 'register'"
        @submit.prevent="submit(mode === 'setup' ? 'setup' : 'register')"
        novalidate
      >
        <Message v-if="mode === 'setup'" closable type="info">{{ t('auth.tokenHelp') }}</Message>
        <div v-if="mode === 'setup'" class="field">
          <label for="setup-token">{{ t('auth.setupToken') }}</label>
          <NInput
            placeholder=""
            v-model:value="setupForm.token"
            type="password"
            :status="!!fields.token ? 'error' : undefined"
            :disabled="busy"
            :input-props="{ id: 'setup-token', autocomplete: 'off', 'aria-describedby': 'setup-token-error' }"
          ></NInput>
          <small v-if="fields.token" id="setup-token-error" class="field-error">{{ t(fields.token) }}</small>
        </div>
        <template v-if="mode !== 'setup' || localEnabled"
          ><div class="field">
            <label for="setup-name">{{ t('auth.name') }}</label>
            <NInput
              placeholder=""
              v-model:value="setupForm.name"
              maxlength="120"
              :status="!!fields.name ? 'error' : undefined"
              :disabled="busy"
              :input-props="{ id: 'setup-name', autocomplete: 'name', 'aria-describedby': 'setup-name-error' }"
            ></NInput>
            <small v-if="fields.name" id="setup-name-error" class="field-error">{{ t(fields.name) }}</small>
          </div>
          <div class="field">
            <label for="setup-email">{{ t('auth.email') }}</label>
            <NInput
              placeholder=""
              v-model:value="setupForm.email"
              :status="!!fields.email ? 'error' : undefined"
              :disabled="busy"
              :input-props="{
                id: 'setup-email',
                type: 'email',
                autocomplete: 'email',
                'aria-describedby': 'setup-email-error',
              }"
            ></NInput>
            <small v-if="fields.email" id="setup-email-error" class="field-error">{{ t(fields.email) }}</small>
          </div>
          <div class="field">
            <label for="setup-password">{{ t('auth.password') }}</label>
            <NInput
              placeholder=""
              v-model:value="setupForm.password"
              show-password-on="click"
              :status="!!fields.password ? 'error' : undefined"
              :disabled="busy"
              type="password"
              :input-props="{
                id: 'setup-password',
                autocomplete: 'new-password',
                'aria-describedby': 'setup-password-help setup-password-error',
              }"
            ></NInput>
            <small id="setup-password-help">{{ t('auth.passwordHelp') }}</small>
            <small v-if="fields.password" id="setup-password-error" class="field-error">{{ t(fields.password) }}</small>
          </div>
          <div class="field">
            <label for="setup-confirmation">{{ t('auth.passwordConfirmation') }}</label>
            <NInput
              placeholder=""
              v-model:value="setupForm.password_confirmation"
              :disabled="busy"
              type="password"
              :input-props="{ id: 'setup-confirmation', autocomplete: 'new-password' }"
            ></NInput>
          </div>
          <Button attr-type="submit" :loading="busy" class="submit-button" type="primary"
            ><template #icon><AppIcon name="userPlus" /></template
            ><span>{{ t(mode === 'setup' ? 'auth.createAdministrator' : 'auth.register') }}</span></Button
          ></template
        >
      </form>
      <div v-if="mode === 'setup' && oidcEnabled" class="login-options">
        <hr class="auth-divider" />
        <Button attr-type="button" :loading="busy" class="submit-button" @click="setupOidc" type="primary"
          ><template #icon><OidcProviderIcon :name="siteBranding.oidcProviderIcon" /></template
          ><span>{{ t('auth.oidcSetup', { provider: oidcProviderName }) }}</span></Button
        >
        <small>{{ t('auth.oidcSetupHelp') }}</small>
      </div>
      <Message v-if="mode === 'login' && mobilePairingCode" type="info" role="status">{{
        t('mobilePairing.signInHelp')
      }}</Message>
      <form v-if="mode === 'login' && localEnabled" @submit.prevent="submit('login')" novalidate>
        <div class="field">
          <label for="login-email">{{ t('auth.email') }}</label>
          <NInput
            placeholder=""
            v-model:value="loginForm.email"
            :status="!!fields.email ? 'error' : undefined"
            :disabled="busy"
            :input-props="{
              id: 'login-email',
              type: 'email',
              autocomplete: 'username',
              'aria-describedby': 'login-email-error',
            }"
          ></NInput>
          <small v-if="fields.email" id="login-email-error" class="field-error">{{ t(fields.email) }}</small>
        </div>
        <div class="field">
          <label for="login-password">{{ t('auth.password') }}</label>
          <NInput
            placeholder=""
            v-model:value="loginForm.password"
            show-password-on="click"
            :status="!!fields.password ? 'error' : undefined"
            :disabled="busy"
            type="password"
            :input-props="{
              id: 'login-password',
              autocomplete: 'current-password',
              'aria-describedby': 'login-password-error',
            }"
          ></NInput>
          <small v-if="fields.password" id="login-password-error" class="field-error">{{ t(fields.password) }}</small>
        </div>
        <Button attr-type="submit" :loading="busy" class="submit-button" type="primary"
          ><template #icon><AppIcon name="login" /></template><span>{{ t('auth.login') }}</span></Button
        >
      </form>
      <div v-if="mode === 'login' && (localEnabled || oidcEnabled || passkeysEnabled)" class="login-options">
        <div v-if="localEnabled" class="auth-links">
          <Button
            v-if="registrationEnabled"
            type="default"
            text
            :disabled="busy"
            class="auth-option-link"
            @click="
              mode = 'register';
              error = '';
              fields = {};
            "
            ><span>{{ t('auth.register') }}</span></Button
          >
          <Button type="default" text :disabled="busy" class="auth-option-link forgot-password-link" @click="openRecovery"
            ><span>{{ t('passwordRecovery.open') }}</span></Button
          >
        </div>
        <hr v-if="localEnabled && (oidcEnabled || passkeysEnabled)" class="auth-divider" />
        <Button v-if="passkeysEnabled" attr-type="button" :disabled="busy" class="submit-button" @click="submit('passkey')"
          ><template #icon><AppIcon name="key" /></template><span>{{ t('auth.passkeyLogin') }}</span></Button
        >
        <a v-if="oidcEnabled" class="oidc-login" href="/api/v1/auth/oidc/redirect" referrerpolicy="no-referrer" @click.exact="rememberOidcMenu"
          ><OidcProviderIcon :name="siteBranding.oidcProviderIcon" />{{
            t('auth.oidcLogin', { provider: oidcProviderName })
          }}</a
        >
      </div>
      <Button
        v-if="mode === 'register'"
        type="default"
        text
        :disabled="busy"
        class="recovery-link"
        @click="
          mode = 'login';
          error = '';
          fields = {};
          setupForm.password = setupForm.password_confirmation = '';
        "
        ><span>{{ t('auth.backToLogin') }}</span></Button
      >
      <Message
        v-if="(mode === 'setup' || (mode === 'login' && !passkeysEnabled)) && !localEnabled && !oidcEnabled"
        type="warning"
        closable
        >{{ t('auth.noSignIn') }}</Message
      ></template
    ></Card
  >
</template>
