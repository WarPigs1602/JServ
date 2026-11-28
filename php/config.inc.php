<?php
declare(strict_types=1);

// Never executable on its own (direct request); only include it from auth.php.
if (!defined('AUTH_PHP')) {
    http_response_code(404);
    exit;
}

/*
 * Settings for auth.php. Exactly one mode:
 *   - external SQL server: set 'host' (PostgreSQL)
 *   - SQLite:              leave 'host' empty and set 'sqlite_path'
 * Keep this file outside the web root. Use a restricted database account
 * (SELECT on jserv_auth_ids, SELECT + UPDATE(activated) on jserv_chanserv_users).
 */
$settings = [
    'host' => '',           // external PostgreSQL server, e.g. db.example.net
    'port' => 5432,
    'dbname' => 'jserv',
    'username' => '',
    'password' => '',
    'sslmode' => 'require', // disable, require, verify-ca, verify-full
    'sqlite_path' => '/path/to/jserv/data/jserv.db',
    'require_https' => true, // reject plain-HTTP requests; false only behind a TLS proxy that sets HTTPS
    'rate_dir' => '',       // writable dir for rate-limit state; empty = system temp dir
    'secret' => 'replace-with-random-secret-min-32-chars', // must equal authSecret of the chanserv service (min. 32 chars)
];

function config_fail(string $message): never
{
    error_log('config.inc.php: ' . $message);
    http_response_code(500);
    exit;
}

if (strlen($settings['secret']) < 32 || str_starts_with($settings['secret'], 'replace-')) {
    config_fail('secret must be a random value of at least 32 characters');
}

if ($settings['host'] !== '') {
    if (!in_array($settings['sslmode'], ['disable', 'require', 'verify-ca', 'verify-full'], true)) {
        config_fail('invalid sslmode');
    }
    $dsn = sprintf(
        'pgsql:host=%s;port=%d;dbname=%s;sslmode=%s',
        $settings['host'],
        (int) $settings['port'],
        $settings['dbname'],
        $settings['sslmode']
    );
    $username = $settings['username'];
    $password = $settings['password'];
} else {
    if ($settings['sqlite_path'] === '') {
        config_fail('neither host nor sqlite_path configured');
    }
    $dsn = 'sqlite:' . $settings['sqlite_path'];
    $username = '';
    $password = '';
}

return [
    'dsn' => $dsn,
    'username' => $username === '' ? null : $username,
    'password' => $password === '' ? null : $password,
    'secret' => $settings['secret'],
    'require_https' => (bool) $settings['require_https'],
    'rate_dir' => $settings['rate_dir'] !== '' ? $settings['rate_dir'] : sys_get_temp_dir(),
];
