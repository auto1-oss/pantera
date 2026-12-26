<?php

namespace PanteraCt\Helper;

final class Helper
{
    public static function greet(string $name): string
    {
        return "Hello, {$name}!";
    }
}
