import { computed, type Ref } from 'vue';
import type { AuthUser } from '../api/auth';
import type { AppPanel, BreadcrumbItem, NavigationGroup, NavigationItem, Workspace } from '../navigation';

export function useWorkspaceNavigation(user: Ref<AuthUser | null>, panel: Ref<AppPanel>) {
  const workspaces = computed<Workspace[]>(() => {
    const items: Workspace[] = [
      {
        id: 'culture',
        label: 'workspaces.culture',
        description: 'workspaces.cultureHelp',
        icon: 'leaf',
        panels: [
          { id: 'plants', label: 'workspaces.tabs.plants', accessibleLabel: 'plants.manage', icon: 'leaf' },
          { id: 'catalog', label: 'workspaces.tabs.strains', accessibleLabel: 'catalog.manage', icon: 'strain' },
          { id: 'locations', label: 'workspaces.tabs.sites', accessibleLabel: 'locations.manage', icon: 'location' },
          { id: 'overview', label: 'workspaces.tabs.overview', icon: 'chart' },
        ],
      },
      {
        id: 'monitoring',
        label: 'workspaces.monitoring',
        description: 'workspaces.monitoringHelp',
        icon: 'monitor',
        panels: [
          { id: 'assets', label: 'workspaces.tabs.assets', accessibleLabel: 'assets.manage', icon: 'device' },
          {
            id: 'measurements',
            label: 'workspaces.tabs.measurements',
            accessibleLabel: 'measurements.manage',
            icon: 'chart',
          },
          { id: 'alerts', label: 'workspaces.tabs.alerts', accessibleLabel: 'alerts.manage', icon: 'bell' },
          { id: 'events', label: 'workspaces.tabs.events', accessibleLabel: 'events.manage', icon: 'journal' },
        ],
      },
      {
        id: 'tools',
        label: 'workspaces.tools',
        description: 'workspaces.toolsHelp',
        icon: 'tools',
        panels: [
          { id: 'trichomes', label: 'workspaces.tabs.trichomes', icon: 'microscope' },
          { id: 'lightMeter', label: 'workspaces.tabs.lightMeter', icon: 'sun' },
        ],
      },
    ];
    for (const workspace of items) {
      workspace.sections = workspace.panels.map(({ id, label, icon }) => ({ id, label, icon, panels: [id] }));
    }
    const integration: Workspace = {
      id: 'integration',
      label: 'workspaces.integration',
      description: 'workspaces.integrationHelp',
      icon: 'plug',
      panels: [
        { id: 'ha', label: 'navigation.homeAssistant', icon: 'homeassistant' },
        { id: 'homebridge', label: 'workspaces.homebridge', icon: 'homebridge' },
        { id: 'mqtt', label: 'workspaces.tabs.mqtt', accessibleLabel: 'mqtt.manage', icon: 'plug' },
        { id: 'bluetooth', label: 'navigation.bluetooth', icon: 'bluetooth' },
        { id: 'http', label: 'workspaces.tabs.http', accessibleLabel: 'httpIngestion.manage', icon: 'plug' },
        {
          id: 'sources',
          label: 'workspaces.tabs.sources',
          accessibleLabel: 'sourceDiagnostics.manage',
          icon: 'diagnostics',
        },
      ],
      sections: [
        { id: 'ha', label: 'navigation.homeAssistant', icon: 'homeassistant', panels: ['ha'] },
        { id: 'homebridge', label: 'workspaces.homebridge', icon: 'homebridge', panels: ['homebridge'] },
        { id: 'mqtt', label: 'workspaces.tabs.transports', icon: 'plug', panels: ['mqtt', 'http'] },
        { id: 'bluetooth', label: 'navigation.bluetooth', icon: 'bluetooth', panels: ['bluetooth'] },
        {
          id: 'sources',
          label: 'workspaces.tabs.sources',
          accessibleLabel: 'sourceDiagnostics.manage',
          icon: 'diagnostics',
          panels: ['sources'],
        },
      ],
    };
    if (canManage('integrations.manage')) {
      if (user.value?.locationAccess != null) {
        integration.panels = integration.panels.filter((item) => item.id !== 'bluetooth');
        integration.sections = integration.sections!.filter((item) => item.id !== 'bluetooth');
      }
      items.push(integration);
    }
    const administration: Workspace = {
      id: 'administration',
      label: 'workspaces.administration',
      description: 'workspaces.administrationHelp',
      icon: 'shield',
      panels: [
        { id: 'instanceSettings', label: 'instanceSettings.title', icon: 'settings' },
        { id: 'users', label: 'workspaces.tabs.users', accessibleLabel: 'users.manage', icon: 'users' },
        { id: 'profiles', label: 'workspaces.tabs.profiles', accessibleLabel: 'accessProfiles.manage', icon: 'shield' },
        { id: 'cycleSettings', label: 'workspaces.tabs.cycle', accessibleLabel: 'navigation.lifecycle', icon: 'refresh' },
        { id: 'inventory', label: 'workspaces.tabs.inventory', accessibleLabel: 'inventory.manage', icon: 'inventory' },
        { id: 'documents', label: 'workspaces.tabs.documents', accessibleLabel: 'documents.manage', icon: 'folder' },
        { id: 'catalogs', label: 'workspaces.tabs.catalogs', icon: 'library' },
      ],
      sections: [
        {
          id: 'instanceSettings',
          label: 'instanceSettings.title',
          icon: 'settings',
          panels: ['instanceSettings', 'cycleSettings', 'catalogs', 'notifications'],
        },
        { id: 'users', label: 'workspaces.tabs.users', icon: 'users', panels: ['users', 'profiles'] },
        { id: 'inventory', label: 'workspaces.tabs.inventory', icon: 'inventory', panels: ['inventory'] },
        { id: 'documents', label: 'workspaces.tabs.documents', icon: 'folder', panels: ['documents'] },
      ],
    };
    if (!user.value?.permissions.includes('administration.view')) {
      administration.panels = administration.panels.filter((item) =>
        ['instanceSettings', 'inventory', 'documents'].includes(item.id),
      );
      administration.sections = administration.sections!.filter((section) =>
        administration.panels.some((item) => item.id === section.id),
      );
    }
    administration.panels.push({ id: 'notifications', label: 'workspaces.tabs.notifications', icon: 'notification' });
    items.push(administration);
    items.push({
      id: 'profile',
      label: 'navigation.account',
      description: 'workspaces.accountHelp',
      icon: 'user',
      panels: [
        { id: 'account', label: 'workspaces.tabs.account', icon: 'user' },
        { id: 'accountPreferences', label: 'workspaces.tabs.accountPreferences', icon: 'palette' },
        { id: 'accountAccess', label: 'workspaces.tabs.accountAccess', icon: 'shield' },
        { id: 'security', label: 'workspaces.tabs.security', icon: 'shield' },
        { id: 'accountNotifications', label: 'workspaces.tabs.notifications', icon: 'notification' },
      ],
    });
    return items;
  });
  const activeWorkspace = computed(() =>
    workspaces.value.find((workspace) => workspace.panels.some((item) => item.id === panel.value)),
  );
  const home: NavigationItem = { id: 'home', label: 'dashboard.manage', icon: 'home' };
  const navigation = computed<NavigationGroup[]>(() => [
    {
      label: 'workspaces.browse',
      items: [
        home,
        ...workspaces.value
          .filter((workspace) => workspace.id !== 'profile')
          .map((workspace) => ({
            id: workspace.panels[0]!.id,
            workspace: workspace.id,
            label: workspace.label,
            icon: workspace.icon,
            panels: workspace.panels.map((item) => item.id),
            children: workspace.sections,
          })),
      ],
    },
  ]);
  const breadcrumb = computed<BreadcrumbItem[]>(() => {
    const workspace = activeWorkspace.value;
    const roots: NavigationItem[] = [
      home,
      ...workspaces.value.map((item) => ({ id: item.panels[0]!.id, label: item.label, icon: item.icon })),
    ];
    if (!workspace) return [{ ...roots[0]!, alternatives: roots }];
    const path: BreadcrumbItem[] = [];
    path.push({ id: workspace.panels[0]!.id, label: workspace.label, icon: workspace.icon, alternatives: roots });
    const section = workspace.sections?.find((item) => item.panels.includes(panel.value));
    const settingsSection = workspace.sections?.find((item) => item.id === 'instanceSettings');
    const pages = workspace.id === 'administration' ? (workspace.sections ?? []) : workspace.panels;
    if (section && section.id !== panel.value && section !== settingsSection)
      path.push({ ...section, alternatives: workspace.sections });
    const current = workspace.panels.find(
      (item) => item.id === (settingsSection && section === settingsSection ? settingsSection.id : panel.value),
    );
    if (current) path.push({ ...current, alternatives: pages });
    return path;
  });
  const allowedPanels = computed(
    () => new Set<AppPanel>(['home', ...workspaces.value.flatMap((workspace) => workspace.panels.map((item) => item.id))]),
  );
  function canManage(permission: string): boolean {
    return !!user.value && user.value.permissions.includes(permission);
  }

  return { workspaces, navigation, activeWorkspace, breadcrumb, allowedPanels, canManage };
}
