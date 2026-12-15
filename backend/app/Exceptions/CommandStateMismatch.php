<?php

namespace App\Exceptions;

class CommandStateMismatch extends AssetException
{
    public function __construct(public readonly bool $observedOn)
    {
        parent::__construct('assets.power.uncertain', 502);
    }
}
