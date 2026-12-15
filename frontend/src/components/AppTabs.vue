<script lang="ts">
import { cloneVNode, defineComponent, Fragment, h, isVNode, ref, useId, watch, type Slots, type VNode } from 'vue';
import { useI18n } from 'vue-i18n';
import AppIcon from './AppIcon.vue';
import { useCompactLayout } from '../lib/compact-layout';
import { NDropdown, NTabs, NTab, NTabPane } from 'naive-ui';

// Keep tab semantics and keyboard navigation consistent across application workspaces.
export default defineComponent({
 inheritAttrs: false,
 props: { value: [String, Number], sections: Boolean },
 emits: ['update:value'],
 setup(props, { attrs, slots, emit }) {
  const prefix = useId();
  const compact = props.sections ? useCompactLayout() : null;
  const { t } = useI18n();
  const menuOpen = ref(false);
  if (compact) watch(compact, () => { menuOpen.value = false; });
  const select = (value: string | number) => emit('update:value', value);
  function tabNodes(nodes: VNode[]): VNode[] {
   return nodes.map(node => {
    if (!isVNode(node)) return node;
    if (node.type === Fragment && Array.isArray(node.children)) return cloneVNode({ ...node, children: tabNodes(node.children as VNode[]) });
    if (node.type !== NTab && node.type !== NTabPane) return node;
    const original = node.props ?? {}; const name = original.name;
    const tabId = original.id ?? `${prefix}-tab-${name}`; const panelId = `${prefix}-panel-${name}`;
    const tab = { ...original.tabProps, id: tabId, role: 'tab', 'aria-selected': String(props.value === name), 'aria-disabled': String(!!original.disabled), tabindex: props.value === name ? 0 : -1,
     ...(original['data-testid'] ? { 'data-testid': original['data-testid'] } : {}), ...(original['aria-label'] ? { 'aria-label': original['aria-label'] } : {}), ...(node.type === NTabPane ? { 'aria-controls': panelId } : {}) };
    return cloneVNode(node, node.type === NTabPane ? { id: panelId, role: 'tabpanel', 'aria-labelledby': tabId, 'data-testid': undefined, 'aria-label': undefined, tabProps: tab } : tab);
   });
  }
  function keydown(event: KeyboardEvent) {
   if (!['ArrowLeft', 'ArrowRight', 'Home', 'End', 'Enter', ' '].includes(event.key) || !(event.target instanceof HTMLElement)) return;
   const current = event.target.closest<HTMLElement>('[role="tab"]'); const root = event.currentTarget as HTMLElement;
   if (!current || current.closest('.app-tabs') !== root) return;
   const tabs = Array.from(root.querySelectorAll<HTMLElement>('[role="tab"]')).filter(tab => tab.closest('.app-tabs') === root && tab.getAttribute('aria-disabled') !== 'true');
   const index = tabs.indexOf(current); if (index < 0) return;
   event.preventDefault();
   const next = event.key === 'Home' ? tabs[0] : event.key === 'End' ? tabs.at(-1) : event.key === 'ArrowRight' ? tabs[(index + 1) % tabs.length] : event.key === 'ArrowLeft' ? tabs[(index - 1 + tabs.length) % tabs.length] : current;
   next?.focus(); next?.click();
  }
  function semantics(instance: unknown) {
   const element = (instance as { $el?: HTMLElement } | null)?.$el;
   const nav = element?.querySelector<HTMLElement>(':scope > .n-tabs-nav');
   if (nav && element?.classList.contains('section-menu')) {
    nav.removeAttribute('role'); nav.removeAttribute('aria-label');
    return;
   }
   if (nav) { nav.setAttribute('role', 'tablist'); if (typeof attrs['aria-label'] === 'string') nav.setAttribute('aria-label', attrs['aria-label']); }
  }
  return () => {
   const nodes = tabNodes(slots.default?.() ?? []);
   const options = compact?.value ? sectionOptions(nodes) : [];
   const current = options.find(option => option.key === props.value);
   const condensed = current && options.length > 2;
   const menu = () => h(NDropdown, {
    options, trigger: 'click', placement: 'bottom-start', scrollable: true, width: 'trigger',
    menuProps: () => ({ role: 'menu', 'aria-label': t('collection.sections'), style: 'max-height:min(65dvh, 26rem)' }),
    nodeProps: option => ({ role: 'menuitem', 'aria-current': option.key === props.value ? 'page' : undefined, 'aria-disabled': option.disabled ? 'true' : undefined }),
    value: props.value, onSelect: select, onUpdateShow: (open: boolean) => { menuOpen.value = open; },
   }, { default: () => h('button', {
    type: 'button', class: 'section-trigger', 'aria-haspopup': 'menu', 'aria-expanded': menuOpen.value,
   }, [h('span', { class: 'section-hint' }, t('collection.sections')), current?.label(), h(AppIcon, { name: 'chevron' })]) });
   return h(NTabs, {
    ...attrs, ref: semantics, value: props.value, class: ['app-tabs', attrs.class, { 'section-tabs': props.sections, 'section-menu': condensed, 'section-pair': options.length === 2 }],
    onKeydown: keydown, 'onUpdate:value': select,
   }, { ...slots, default: () => nodes, prefix: condensed ? menu : slots.prefix });
  };
 },
});

// Reuse the live tab slots, including their localized labels, icons and permission checks.
function sectionOptions(nodes: VNode[]) {
 const options: { key: string | number; label: () => VNode; disabled: boolean }[] = [];
 for (const node of nodes) {
  if (node.type === Fragment && Array.isArray(node.children)) options.push(...sectionOptions(node.children as VNode[]));
  if (node.type !== NTab && node.type !== NTabPane) continue;
  const render = (node.children as Slots)?.[node.type === NTab ? 'default' : 'tab'];
  if (render) options.push({
   key: node.props?.name, disabled: !!node.props?.disabled,
   label: () => h('span', { class: 'section-title' }, render()),
  });
 }
 return options;
}
</script>

<style>
.section-menu > .n-tabs-nav > .n-tabs-nav-scroll-wrapper { display: none; }
.section-menu > .n-tabs-nav > .n-tabs-nav__prefix { width: 100%; padding: 0; }
.section-trigger {
 display: flex; align-items: center; gap: var(--space-2); width: 100%; min-height: 2.6rem; padding: var(--space-2) var(--space-3);
 background: var(--theme-subtle); color: var(--theme-text); border: 1px solid var(--theme-border); border-radius: .65rem;
 font: inherit; font-weight: 600; cursor: pointer; text-align: start;
}
.section-trigger:is(:hover, :focus-visible, [aria-expanded="true"]) { border-color: var(--theme-focus); }
.section-title { display: flex; align-items: center; gap: var(--ui-icon-gap); font-size: .875rem; white-space: normal; }
.section-title svg, .section-trigger > svg { width: 1.1rem; height: 1.1rem; flex-shrink: 0; }
.section-trigger > svg { margin-inline-start: auto; }
.section-trigger[aria-expanded="false"] > svg { transform: rotate(-90deg); }
.section-hint { position: absolute; clip-path: inset(50%); height: 1px; width: 1px; overflow: hidden; }

.section-pair > .n-tabs-nav :is(.n-tabs-nav-scroll-content, .n-tabs-wrapper) { width: 100%; }
.section-pair > .n-tabs-nav :is(.n-tabs-tab-pad, .n-tabs-scroll-padding) { display: none; }
.section-pair > .n-tabs-nav .n-tabs-tab-wrapper { flex: 1 1 0; min-width: 0; }
.section-pair > .n-tabs-nav .n-tabs-tab {
 width: 100%; min-width: 0; justify-content: center; padding: var(--space-2) var(--space-1);
 min-height: 2.75rem; white-space: normal; text-align: center; line-height: 1.3;
}
.section-pair > .n-tabs-nav .n-tabs-tab__label { gap: var(--ui-icon-gap); }

.section-tabs:not(.section-menu) { container: section-tabs / inline-size; }
@container section-tabs (max-width: 70rem) {
 .settings-tabs > .n-tabs-nav .n-tabs-nav-scroll-content { width: 100%; }
 .settings-tabs > .n-tabs-nav .n-tabs-wrapper { display: grid; width: 100%; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--space-1); }
 .settings-tabs > .n-tabs-nav :is(.n-tabs-tab-pad, .n-tabs-scroll-padding, .n-tabs-bar) { display: none; }
 .settings-tabs > .n-tabs-nav .n-tabs-tab { width: 100%; padding: var(--space-2); box-sizing: border-box; border-radius: .45rem; white-space: normal; }
 .settings-tabs > .n-tabs-nav .n-tabs-tab[aria-selected="true"] { background: var(--theme-subtle); box-shadow: inset 0 -2px var(--theme-accent); }
}
@container section-tabs (max-width: 44rem) {
 .settings-tabs > .n-tabs-nav .n-tabs-wrapper { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
