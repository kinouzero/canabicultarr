<?php

namespace App\Http\Requests;

use App\Models\Strain;
use Illuminate\Foundation\Http\FormRequest;

class BatchUpdateStrainsRequest extends FormRequest
{
    public function authorize(): bool
    {
        return $this->user()->can('updateAny', Strain::class);
    }

    public function rules(): array
    {
        $traits = SaveStrainRequest::traitRules();
        $rules = [
            'strains' => ['required', 'list', 'array', 'min:1', 'max:100'],
            'strains.*' => ['required', 'array:id,version'],
            'strains.*.id' => ['required', 'uuid', 'distinct:ignore_case'],
            'strains.*.version' => ['required', 'integer', 'min:1'],
            'changes' => ['required', 'array:'.implode(',', array_keys($traits)), 'min:1'],
        ];
        foreach ($traits as $key => $constraints) {
            $rules['changes.'.$key] = $constraints;
        }

        return $rules;
    }

    public function messages(): array
    {
        return ['*' => 'catalog.validation.invalid'];
    }
}
