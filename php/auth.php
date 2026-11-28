<?php
declare(strict_types=1);

/*
 * Counterpart of the JServ registration mail: auth.php?auth=<auth-id>&h=<proof>
 *   auth  random 256-bit token (only its SHA-256 is stored in jserv_auth_ids)
 *   h     HMAC-SHA256(secret, accountId ":" auth); registration data is only shown if it matches
 * A valid call also activates the account (jserv_chanserv_users.activated = 1).
 * Every failure looks identical to the client. Failed requests are rate-limited per client address.
 */
define('AUTH_PHP', true);

ini_set('display_errors', '0');
ini_set('log_errors', '1');
error_reporting(E_ALL);
header_remove('X-Powered-By');

const RATE_MAX_FAILURES = 10;
const RATE_WINDOW_SECONDS = 600;

function respond(int $status, array $payload): never
{
    http_response_code($status);
    header('Content-Type: application/json; charset=UTF-8');
    header('Cache-Control: no-store, max-age=0');
    header('Pragma: no-cache');
    header('Referrer-Policy: no-referrer');
    header('X-Content-Type-Options: nosniff');
    header('X-Frame-Options: DENY');
    header('X-Robots-Tag: noindex, nofollow');
    header('Cross-Origin-Resource-Policy: same-origin');
    header('Permissions-Policy: interest-cohort=()');
    header('Strict-Transport-Security: max-age=31536000');
    header("Content-Security-Policy: default-src 'none'; frame-ancestors 'none'");
    echo json_encode($payload, JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES | JSON_PRETTY_PRINT) . "\n";
    exit;
}

set_error_handler(static function (int $severity, string $message, string $file, int $line): bool {
    if ((error_reporting() & $severity) === 0) {
        return false; // suppressed with @
    }
    error_log("auth.php: $message in $file:$line");
    respond(500, ['error' => 'internal_error']);
});
set_exception_handler(static function (Throwable $e): void {
    error_log('auth.php: ' . $e->getMessage());
    respond(500, ['error' => 'internal_error']);
});

/** Failure counter per client address in a small flock-protected file. */
function rate_file(array $config): string
{
    $addr = (string) ($_SERVER['REMOTE_ADDR'] ?? '');
    return rtrim($config['rate_dir'], '/') . '/jserv_auth_rl_' . hash('sha256', $addr);
}

function rate_failures(string $file): array
{
    $now = time();
    $raw = @file_get_contents($file);
    $times = $raw === false ? [] : array_map('intval', explode(',', $raw));
    return array_values(array_filter($times, static fn (int $t): bool => $t > $now - RATE_WINDOW_SECONDS));
}

function rate_blocked(string $file): bool
{
    return count(rate_failures($file)) >= RATE_MAX_FAILURES;
}

function rate_record_failure(string $file): void
{
    $handle = @fopen($file, 'c+');
    if ($handle === false) {
        return;
    }
    if (flock($handle, LOCK_EX)) {
        $times = rate_failures($file);
        $times[] = time();
        ftruncate($handle, 0);
        fwrite($handle, implode(',', array_slice($times, -RATE_MAX_FAILURES)));
        flock($handle, LOCK_UN);
    }
    fclose($handle);
    @chmod($file, 0600);
}

function reject(string $rateFile): never
{
    rate_record_failure($rateFile);
    usleep(random_int(100000, 300000));
    respond(404, ['error' => 'invalid_or_expired_auth_id']);
}

$config = require __DIR__ . '/config.inc.php';

$https = ($_SERVER['HTTPS'] ?? '') !== '' && strtolower((string) $_SERVER['HTTPS']) !== 'off';
if ($config['require_https'] && !$https) {
    respond(403, ['error' => 'https_required']);
}

$method = $_SERVER['REQUEST_METHOD'] ?? 'GET';
if ($method !== 'GET' && $method !== 'HEAD') {
    header('Allow: GET, HEAD');
    respond(405, ['error' => 'method_not_allowed']);
}

$rateFile = rate_file($config);
if (rate_blocked($rateFile)) {
    header('Retry-After: ' . RATE_WINDOW_SECONDS);
    respond(429, ['error' => 'too_many_requests']);
}

$authId = $_GET['auth'] ?? null;
$proof = $_GET['h'] ?? null;
if (
    strlen((string) ($_SERVER['QUERY_STRING'] ?? '')) > 200
    || count($_GET) !== 2
    || !is_string($authId) || preg_match('/\A[A-Za-z0-9_-]{43}\z/', $authId) !== 1
    || !is_string($proof) || preg_match('/\A[0-9a-f]{64}\z/', $proof) !== 1
) {
    reject($rateFile);
}

try {
    $pdo = new PDO($config['dsn'], $config['username'], $config['password'], [
        PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
        PDO::ATTR_EMULATE_PREPARES => false,
        PDO::ATTR_STRINGIFY_FETCHES => false,
        PDO::ATTR_PERSISTENT => false,
        PDO::ATTR_TIMEOUT => 5,
    ]);
    $statement = $pdo->prepare(
        'SELECT u.username, u.email, u.user_id, u.created_at, a.expires_at '
        . 'FROM jserv_auth_ids a JOIN jserv_chanserv_users u ON u.username_key = a.username_key '
        . 'WHERE a.token_hash = :hash AND a.expires_at > :now'
    );
    $statement->execute([':hash' => hash('sha256', $authId), ':now' => time()]);
    $row = $statement->fetch(PDO::FETCH_ASSOC);
} catch (PDOException $e) {
    error_log('auth.php: ' . $e->getMessage());
    respond(500, ['error' => 'internal_error']);
}

// The HMAC is computed even for unknown tokens so timing does not reveal whether a token exists.
$expected = hash_hmac('sha256', ($row === false ? 0 : (int) $row['user_id']) . ':' . $authId, $config['secret']);
if ($row === false || !hash_equals($expected, $proof)) {
    reject($rateFile);
}

// Valid link: activate the account (idempotent, so repeated or scanner requests are harmless).
try {
    $activate = $pdo->prepare('UPDATE jserv_chanserv_users SET activated = 1 WHERE user_id = :id AND activated = 0');
    $activate->execute([':id' => (int) $row['user_id']]);
} catch (PDOException $e) {
    error_log('auth.php: ' . $e->getMessage());
    respond(500, ['error' => 'internal_error']);
}

respond(200, [
    'registration' => [
        'username' => $row['username'],
        'email' => $row['email'],
        'accountId' => $row['user_id'] === null ? null : (int) $row['user_id'],
        'activated' => true,
        'registeredAt' => gmdate('c', (int) $row['created_at']),
        'authIdExpiresAt' => gmdate('c', (int) $row['expires_at']),
    ],
]);
