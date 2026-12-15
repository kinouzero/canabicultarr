<?php

namespace App\Http\Requests;

use App\Services\CollectionPagination;
use App\Services\IntegrationChannelFilters;
use App\Services\RemoteSensorImport;
use Illuminate\Foundation\Http\FormRequest;

class HomebridgeRequest extends FormRequest
{
    public function authorize(): bool
    {
        return $this->user()->can('integrations.manage');
    }

    public function rules(): array
    {
        if ($this->isMethod('DELETE')) {
            return ['version' => ['required', 'integer', 'min:1']];
        }
        if ($this->isMethod('PATCH')) {
            return ['version' => ['required', 'integer', 'min:1'], 'is_enabled' => ['required', 'boolean']];
        }
        if ($this->routeIs('homebridge.import')) {
            return RemoteSensorImport::selectionRules();
        }

        return [...IntegrationChannelFilters::rules(), 'include_channels' => ['sometimes', 'boolean'], 'per_page' => CollectionPagination::rules(), 'page' => ['sometimes', 'integer', 'min:1']];
    }

    public function messages(): array
    {
        return ['*' => 'measurements.validation.inputInvalid', 'device_ids.*.*' => 'measurements.validation.inputInvalid'];
    }
}
