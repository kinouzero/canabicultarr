<?php

namespace App\Services\Native;

use App\Models\BluetoothDevice;
use App\Models\User;
use App\Services\BluetoothDevices;
use App\Services\BluetoothOperations;
use App\Services\LocationAccess;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Str;

final class ServerBluetoothActions
{
    public const SCREENS = ['serverScanBluetooth', 'serverBluetoothResult', 'serverPairBluetooth', 'serverReadBluetooth', 'serverUnpairBluetooth'];

    public function __construct(private BluetoothOperations $operations) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function menu(User $actor): array
    {
        $status = $this->operations->status($actor);
        $rows = [['label' => $status['transport'] === 'relay' ? 'serverBluetoothRelay' : 'serverBluetoothLocal',
            'badge' => $status['enabled'] ? 'enabled' : 'disabled']];
        if ($status['enabled']) {
            $rows[] = ['screen' => 'serverScanBluetooth', 'id' => (string) Str::uuid()];
            $rows[] = ['label' => 'serverBluetoothHint'];
        }
        if ($status['operationId']) {
            $rows[] = ['screen' => 'serverBluetoothResult', 'id' => $status['operationId']];
        }

        return $rows;
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        Gate::forUser($actor)->authorize('integrations.manage');
        app(LocationAccess::class)->assertGlobal($actor);
        abort_if($search !== '', 422);
        if ($screen === 'serverBluetoothResult') {
            abort_if($values !== null || ! Str::isUuid($id), 422);

            return $this->result($actor, $id, $page);
        }
        abort_if($page !== 1 || ($values !== null && $values !== ['confirm' => 'true']), 422);
        $parts = explode(':', $id);
        $unpair = $screen === 'serverUnpairBluetooth';
        $request = $unpair ? null : array_pop($parts);
        $subject = '';
        if ($screen === 'serverScanBluetooth') {
            abort_unless(! $parts && Str::isUuid($request), 422);
            $kind = 'discover';
            $input = [];
        } elseif ($screen === 'serverPairBluetooth') {
            abort_unless(count($parts) === 2 && Str::isUuid($parts[0]) && Str::isUuid($parts[1]) && Str::isUuid($request), 422);
            $discovery = $this->operations->get($actor, $parts[0]);
            abort_unless($discovery['kind'] === 'discover' && $discovery['status'] === 'completed', 409);
            $candidate = collect($discovery['data'])->firstWhere('id', $parts[1]);
            abort_unless($candidate, 404);
            $subject = $candidate['name'];
            $kind = 'pair';
            $input = ['discovery_id' => $parts[0], 'candidate_id' => $parts[1]];
        } else {
            abort_unless(count($parts) === 2 && Str::isUuid($parts[0]) && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[1])
                && ($unpair || Str::isUuid($request)), 422);
            $device = BluetoothDevice::where('is_enabled', true)->findOrFail($parts[0]);
            abort_unless((string) $device->version === $parts[1], 409);
            $subject = $device->asset->name;
            if ($unpair && $values) {
                app(BluetoothDevices::class)->remove($actor, $device, $device->version);

                return ['saved' => true];
            }
            $kind = 'read';
            $input = ['device_id' => $device->id, 'version' => $device->version];
        }
        if ($values === null) {
            return ['subject' => $subject, 'rows' => [['label' => $screen.'Hint']], 'values' => ['confirm' => 'false']];
        }
        $this->operations->start($actor, $kind, ['request_id' => $request, ...$input]);

        return ['saved' => true];
    }

    private function result(User $actor, string $id, int $page): array
    {
        $operation = $this->operations->get($actor, $id);
        $status = $operation['status'];
        $rows = [['label' => match ($operation['kind']) {
            'discover' => 'serverScanBluetooth',
            'pair' => 'serverPairBluetooth',
            'read' => 'serverReadBluetooth',
        }, 'badge' => match ($status) {
            'pending' => 'serverWaiting',
            'failed' => 'serverFailed',
            'completed' => 'serverCompleted',
        }, 'warning' => $status === 'failed']];
        $data = $operation['data'];
        $more = false;
        if ($status === 'completed' && $operation['kind'] === 'discover') {
            foreach (array_slice($data, ($page - 1) * 20, 20) as $candidate) {
                $rows[] = ['screen' => 'serverPairBluetooth', 'id' => $id.':'.$candidate['id'].':'.Str::uuid(),
                    'name' => $candidate['name'], 'detail' => $candidate['rssi'] === null ? '' : $candidate['rssi'].' dBm'];
            }
            $more = count($data) > $page * 20;
        } elseif ($status === 'completed' && $operation['kind'] === 'pair') {
            $rows[] = ['screen' => 'serverBluetoothDevice', 'id' => $data['id']];
        }
        $rows[] = ['screen' => 'serverBluetooth'];

        return ['rows' => $rows, 'hasNext' => $more];
    }
}
