<?php

namespace App\Http\Requests;

use App\Rules\StockQuantity;
use App\Rules\ZonedTimestamp;
use Illuminate\Foundation\Http\FormRequest;

class CorrectPlantEventRequest extends FormRequest
{
    public function authorize(): bool
    {
        return $this->user()->can('update', $this->route('plant'));
    }

    protected function prepareForValidation(): void
    {
        if (is_string($this->input('type'))) {
            $this->merge(['type' => trim(preg_replace('/\s+/u', ' ', $this->input('type')))]);
        }
    }

    public function rules(): array
    {
        return [
            'version' => ['required', 'integer', 'min:1'],
            'occurred_at' => ['sometimes', 'required', new ZonedTimestamp('plants.validation.invalid')],
            'remove' => ['sometimes', 'boolean'],
            'reason' => ['required', 'string', 'max:500'],
            'comment' => ['sometimes', 'nullable', 'string', 'max:2000'],
            'type' => ['sometimes', 'required', 'string', 'max:80'],
            'water_liters' => ['sometimes', 'nullable', new StockQuantity, 'numeric', 'min:0.001', 'max:1000000'],
            'with_products' => ['sometimes', 'boolean'],
            'amounts' => ['sometimes', 'array', 'list', 'max:20'],
            'amounts.*' => ['required', 'array:movement_id,value'],
            'amounts.*.movement_id' => ['required', 'uuid', 'distinct:ignore_case'],
            'amounts.*.value' => ['required', new StockQuantity, 'numeric', 'min:0.001', 'max:1000000'],
        ];
    }

    public function messages(): array
    {
        return ['*' => 'plants.validation.invalid'];
    }
}
