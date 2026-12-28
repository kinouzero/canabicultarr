<?php

namespace App\Http\Requests;

use Illuminate\Foundation\Http\FormRequest;
use Illuminate\Http\Request;
use Illuminate\Validation\Rule;

class ChangePlantContainerRequest extends FormRequest
{
    public function authorize(): bool
    {
        return $this->user()->can('changeContainer', $this->route('plant'));
    }

    protected function prepareForValidation(): void
    {
        if (is_string($this->input('request_id'))) {
            $this->merge(['request_id' => strtolower($this->input('request_id'))]);
        }
    }

    public function rules(): array
    {
        return [
            'version' => ['required', 'integer', 'min:1'],
            'request_id' => ['required', 'uuid'],
            ...self::containerRules($this, required: true),
        ];
    }

    public static function containerRules(Request $request, bool $required): array
    {
        $remove = $request->boolean('container.remove');
        $selection = [Rule::prohibitedIf($remove), Rule::requiredIf($request->filled('container') && ! $remove), 'uuid'];

        return [
            'container' => [...($required ? ['required'] : ['sometimes', 'nullable']), 'array:inventory_item_id,balance_id,previous,remove'],
            'container.remove' => ['sometimes', 'boolean'],
            'container.inventory_item_id' => $selection,
            'container.balance_id' => $selection,
            'container.previous' => [Rule::excludeIf($request->input('container') === null), 'present_with:container', 'nullable', Rule::in(['recover', 'discard'])],
        ];
    }

    public function messages(): array
    {
        return ['*' => 'plants.validation.invalid'];
    }
}
