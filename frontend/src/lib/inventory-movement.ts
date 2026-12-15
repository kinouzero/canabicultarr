import { computed, reactive, ref } from 'vue';
import type { InventoryItem, MovementInput, MovementKind, StockUnit, StorageLocation } from '../api/inventory';
import { useFieldErrors } from './field-errors';

export const kinds: MovementKind[] = ['receipt', 'issue', 'transfer', 'count'];

export function quantityError(value: string, unit: StockUnit, allowZero = true) {
  if (!/^[0-9]{1,9}(?:\.[0-9]{1,3})?$/.test(value)) return 'inventory.validation.quantityInvalid';
  if (unit === 'piece' && Number(value) % 1 !== 0) return 'inventory.validation.wholePieces';
  return !allowZero && Number(value) === 0 ? 'inventory.validation.quantityPositive' : undefined;
}

export function useInventoryMovement() {
  const movementItem = ref<InventoryItem | null>(null);
  const movement = reactive({ kind: 'receipt' as MovementKind, quantity: '', reason: '' });
  const source = ref<StorageLocation | null>(null);
  const destination = ref<StorageLocation | null>(null);
  const pending = ref<MovementInput | null>(null);
  const movementBaseline = ref('');
  function movementSnapshot() {
    return JSON.stringify([movement, source.value?.id, destination.value?.id]);
  }
  const movementValidation = useFieldErrors(
    () =>
      Object.fromEntries(
        [
          ['kind', 'movement-kind', 'kindInvalid'],
          ['quantity', 'movement-quantity', 'quantityInvalid'],
          ['source', 'inventory-source', 'locationInvalid'],
          ['destination', 'inventory-destination', 'locationInvalid'],
          ['reason', 'movement-reason', 'reasonInvalid'],
        ].map(([field, id, message]) => [field, { id, message: `inventory.validation.${message}` }]),
      ),
    () => ({
      ...movement,
      quantity: JSON.stringify([movement.quantity, movement.kind, movementItem.value?.unit]),
      source: source.value ? source.value.id : null,
      destination: JSON.stringify([destination.value?.id, source.value?.id]),
    }),
  );
  const movementDirty = computed(() => !!movementItem.value && movementSnapshot() !== movementBaseline.value);
  const needsSource = computed(() => ['issue', 'transfer'].includes(movement.kind));
  const needsDestination = computed(() => ['receipt', 'transfer', 'count'].includes(movement.kind));

  function beginMovement(item: InventoryItem, kind: MovementKind) {
    Object.assign(movement, { kind, quantity: '', reason: '' });
    source.value = destination.value = null;
    movementBaseline.value = movementSnapshot();
    movementItem.value = item;
  }

  function prepareMovement(item: InventoryItem): MovementInput | null {
    // When the outcome is unknown, retry with the exact same request and identifier.
    if (pending.value) return pending.value;
    if (!kinds.includes(movement.kind)) movementValidation.set('kind');
    const invalidQuantity = quantityError(movement.quantity, item.unit, movement.kind === 'count');
    if (invalidQuantity) movementValidation.set('quantity', invalidQuantity);
    if (needsSource.value && !source.value) movementValidation.set('source');
    if (needsDestination.value && !destination.value) movementValidation.set('destination');
    if (movement.kind === 'transfer' && source.value && source.value.id === destination.value?.id) {
      movementValidation.set('destination', 'inventory.validation.differentLocations');
    }
    const reason = movement.reason.trim();
    if (reason.length > 500) movementValidation.set('reason');
    if (Object.keys(movementValidation.fields.value).length) {
      void movementValidation.focus();
      return null;
    }
    pending.value = {
      kind: movement.kind,
      quantity: movement.quantity,
      version: item.version,
      request_id: crypto.randomUUID(),
      ...(reason ? { reason } : {}),
      ...(needsSource.value && source.value ? { source: { id: source.value.id } } : {}),
      ...(needsDestination.value && destination.value ? { destination: { id: destination.value.id } } : {}),
    };
    return pending.value;
  }

  return {
    movementItem,
    movement,
    source,
    destination,
    pending,
    movementValidation,
    movementDirty,
    needsSource,
    needsDestination,
    beginMovement,
    prepareMovement,
  };
}
