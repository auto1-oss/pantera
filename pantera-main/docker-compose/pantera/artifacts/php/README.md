# Composer (PHP) client test

`test.sh` drives the real `composer` client against the local docker-compose
stack: it publishes the fixture package `helper-lib/` to the hosted `php`
repository, installs it and Packagist packages through `php_group` and
`php_proxy`, and checks cooldown on `php_proxy` with a Packagist version
released inside the cooldown window, found upstream when the test runs.

## Requirements

- The local stack running (see `../lib/common.sh` for the URLs and credentials)
- PHP 8.x, Composer 2.x, curl, jq, python3

## Usage

```bash
./test.sh                # everything
./test.sh --upload       # publish to php only
./test.sh --cooldown     # cooldown checks only
```

Every run publishes new versions (`1.x.<timestamp>`), so it can be run again
at once. Composer runs with its own `COMPOSER_HOME` in a temp directory; the
test writes its credentials there and removes them on exit.

## Fixture

`helper-lib/` is the package the test archives with `composer archive` and
uploads. Its `composer.json` has no version: the test sets one per upload.
Installed, it prints:

```
Hello, Pantera!
```
