<?php
declare(strict_types=1);

header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');

function reply(int $status, array $body): never
{
    http_response_code($status);
    echo json_encode($body, JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE);
    exit;
}

function requiredString(array $body, string $key, int $maxLength = 256): string
{
    $value = $body[$key] ?? null;
    if (!is_string($value) || $value === '' || strlen($value) > $maxLength) {
        reply(400, ['error' => "Invalid $key"]);
    }
    return $value;
}

function pairingCodeHash(string $code, string $pepper): string
{
    return hash_hmac('sha256', $code, $pepper);
}

function base64UrlEncode(string $value): string
{
    return rtrim(strtr(base64_encode($value), '+/', '-_'), '=');
}

function deriveCredential(string $role, string $deviceId, string $salt, string $code, string $pepper): string
{
    return base64UrlEncode(hash_hmac(
        'sha256',
        "$role|$deviceId|$salt|$code",
        $pepper,
        true
    ));
}

function credentialsFor(array $pairing, string $code, string $pepper): array
{
    $deviceId = (string)$pairing['device_id'];
    $salt = (string)$pairing['pair_salt'];
    return [
        'parentToken' => deriveCredential('parent', $deviceId, $salt, $code, $pepper),
        'childToken' => deriveCredential('child', $deviceId, $salt, $code, $pepper),
        'sharedKey' => deriveCredential('shared', $deviceId, $salt, $code, $pepper),
    ];
}

function authorize(PDO $db, string $deviceId, string $role, string $token): void
{
    if (!in_array($role, ['parent', 'child'], true)) {
        reply(400, ['error' => 'Invalid role']);
    }
    $column = $role === 'parent' ? 'parent_token_hash' : 'child_token_hash';
    $statement = $db->prepare("SELECT $column FROM pairings WHERE device_id = ? AND status = 'paired'");
    $statement->execute([$deviceId]);
    $expected = $statement->fetchColumn();
    if (!is_string($expected) || !hash_equals($expected, hash('sha256', $token))) {
        reply(401, ['error' => 'Unauthorized']);
    }
}

if (!in_array($_SERVER['REQUEST_METHOD'], ['GET', 'POST'], true)) {
    reply(405, ['error' => 'Method not allowed']);
}

$configPath = __DIR__ . '/config.php';
if (!is_file($configPath)) {
    reply(503, ['error' => 'Relay is not configured']);
}
$config = require $configPath;
if (!is_array($config) || strlen((string)($config['pairing_pepper'] ?? '')) < 32) {
    reply(503, ['error' => 'Relay is not configured']);
}

try {
    $db = new PDO(
        sprintf(
            'mysql:host=%s;dbname=%s;charset=utf8mb4',
            $config['db_host'],
            $config['db_name']
        ),
        $config['db_user'],
        $config['db_password'],
        [
            PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
            PDO::ATTR_DEFAULT_FETCH_MODE => PDO::FETCH_ASSOC,
            PDO::ATTR_EMULATE_PREPARES => false,
        ]
    );
    $schema = file_get_contents(__DIR__ . '/schema.sql');
    if ($schema === false) {
        throw new RuntimeException('Relay schema file is unavailable');
    }
    foreach (explode(';', $schema) as $statement) {
        if (trim($statement) !== '') {
            $db->exec($statement);
        }
    }
} catch (PDOException $error) {
    error_log('Family Control relay database initialization failed: ' . $error->getCode());
    reply(503, ['error' => 'Relay database unavailable']);
} catch (RuntimeException $error) {
    error_log('Family Control relay schema initialization failed');
    reply(503, ['error' => 'Relay schema unavailable']);
}

if ($_SERVER['REQUEST_METHOD'] === 'GET') {
    reply(200, ['ok' => true, 'service' => 'family-control-relay', 'database' => 'ready']);
}

$rawBody = file_get_contents('php://input');
if ($rawBody === false || strlen($rawBody) > 7_000_000) {
    reply(413, ['error' => 'Request too large']);
}
try {
    $body = json_decode($rawBody, true, 32, JSON_THROW_ON_ERROR);
} catch (JsonException) {
    reply(400, ['error' => 'Invalid JSON']);
}
if (!is_array($body)) {
    reply(400, ['error' => 'Invalid request body']);
}

$db->exec("DELETE FROM relay_messages WHERE expires_at < UTC_TIMESTAMP()");
$db->exec("DELETE FROM pairings WHERE status = 'waiting' AND expires_at < UTC_TIMESTAMP()");
$db->exec("DELETE FROM pairing_attempts WHERE attempted_at < UTC_TIMESTAMP() - INTERVAL 1 HOUR");

$action = requiredString($body, 'action', 32);
$pepper = (string)$config['pairing_pepper'];

if ($action === 'pair_register') {
    $deviceId = requiredString($body, 'deviceId', 64);
    $code = requiredString($body, 'code', 8);
    $expiresAtMillis = filter_var($body['expiresAtMillis'] ?? null, FILTER_VALIDATE_INT);
    if (!preg_match('/^[a-f0-9-]{36}$/i', $deviceId) ||
        !preg_match('/^[0-9]{8}$/', $code) ||
        $expiresAtMillis === false ||
        $expiresAtMillis <= (int)(microtime(true) * 1000) ||
        $expiresAtMillis > (int)((microtime(true) + 600) * 1000)
    ) {
        reply(400, ['error' => 'Invalid pairing request']);
    }

    $salt = bin2hex(random_bytes(16));
    $expiresAt = gmdate('Y-m-d H:i:s', (int)($expiresAtMillis / 1000));
    $statement = $db->prepare(
        "INSERT INTO pairings
            (device_id, code_hash, pair_salt, expires_at, status)
         VALUES (?, ?, ?, ?, 'waiting')
         ON DUPLICATE KEY UPDATE
            code_hash = VALUES(code_hash),
            pair_salt = VALUES(pair_salt),
            expires_at = VALUES(expires_at),
            status = 'waiting',
            parent_id = NULL,
            parent_token_hash = NULL,
            child_token_hash = NULL"
    );
    $statement->execute([
        $deviceId,
        pairingCodeHash($code, $pepper),
        $salt,
        $expiresAt,
    ]);
    reply(200, ['status' => 'waiting']);
}

if ($action === 'pair_claim') {
    $code = requiredString($body, 'code', 8);
    $parentId = requiredString($body, 'parentId', 36);
    $requestedDeviceId = $body['deviceId'] ?? null;
    if (!preg_match('/^[0-9]{8}$/', $code) ||
        !preg_match('/^[a-f0-9-]{36}$/i', $parentId) ||
        ($requestedDeviceId !== null &&
            (!is_string($requestedDeviceId) || !preg_match('/^[a-f0-9-]{36}$/i', $requestedDeviceId)))
    ) {
        reply(400, ['error' => 'Invalid pairing code']);
    }

    $remoteAddress = (string)($_SERVER['REMOTE_ADDR'] ?? 'unknown');
    $rateKey = hash_hmac('sha256', $remoteAddress, $pepper);
    $db->beginTransaction();
    $attempt = $db->prepare(
        'SELECT COUNT(*) FROM pairing_attempts
         WHERE remote_key_hash = ? AND attempted_at > UTC_TIMESTAMP() - INTERVAL 10 MINUTE'
    );
    $attempt->execute([$rateKey]);
    if ((int)$attempt->fetchColumn() >= 12) {
        $db->rollBack();
        reply(429, ['error' => 'Too many pairing attempts']);
    }
    $db->prepare('INSERT INTO pairing_attempts (remote_key_hash) VALUES (?)')->execute([$rateKey]);

    $sql = 'SELECT * FROM pairings WHERE code_hash = ? AND expires_at > UTC_TIMESTAMP()';
    $parameters = [pairingCodeHash($code, $pepper)];
    if (is_string($requestedDeviceId)) {
        $sql .= ' AND device_id = ?';
        $parameters[] = $requestedDeviceId;
    }
    $sql .= ' LIMIT 1 FOR UPDATE';
    $statement = $db->prepare($sql);
    $statement->execute($parameters);
    $pairing = $statement->fetch();
    if (!$pairing || ($pairing['status'] === 'paired' && $pairing['parent_id'] !== $parentId)) {
        $db->commit();
        reply(404, ['error' => 'Code is invalid or expired']);
    }

    $credentials = credentialsFor($pairing, $code, $pepper);
    $update = $db->prepare(
        "UPDATE pairings
         SET status = 'paired', parent_id = ?, parent_token_hash = ?, child_token_hash = ?
         WHERE device_id = ?"
    );
    $update->execute([
        $parentId,
        hash('sha256', $credentials['parentToken']),
        hash('sha256', $credentials['childToken']),
        $pairing['device_id'],
    ]);
    $db->commit();
    reply(200, [
        'status' => 'paired',
        'deviceId' => $pairing['device_id'],
        'parentToken' => $credentials['parentToken'],
        'sharedKey' => $credentials['sharedKey'],
    ]);
}

if ($action === 'pair_status') {
    $deviceId = requiredString($body, 'deviceId', 64);
    $code = requiredString($body, 'code', 8);
    if (!preg_match('/^[a-f0-9-]{36}$/i', $deviceId) || !preg_match('/^[0-9]{8}$/', $code)) {
        reply(400, ['error' => 'Invalid pairing request']);
    }
    $statement = $db->prepare(
        'SELECT * FROM pairings WHERE device_id = ? AND code_hash = ? AND expires_at > UTC_TIMESTAMP()'
    );
    $statement->execute([$deviceId, pairingCodeHash($code, $pepper)]);
    $pairing = $statement->fetch();
    if (!$pairing) {
        reply(404, ['error' => 'Pairing request expired']);
    }
    if ($pairing['status'] !== 'paired') {
        reply(200, ['status' => 'waiting']);
    }
    $credentials = credentialsFor($pairing, $code, $pepper);
    reply(200, [
        'status' => 'paired',
        'childToken' => $credentials['childToken'],
        'sharedKey' => $credentials['sharedKey'],
    ]);
}

if ($action === 'message_send') {
    $deviceId = requiredString($body, 'deviceId', 64);
    $role = requiredString($body, 'role', 8);
    $token = requiredString($body, 'token', 128);
    $payload = requiredString($body, 'payload', 6_500_000);
    if (!preg_match('/^[a-f0-9-]{36}$/i', $deviceId) ||
        !in_array($role, ['parent', 'child'], true) ||
        base64_decode(strtr($payload, '-_', '+/'), true) === false
    ) {
        reply(400, ['error' => 'Invalid message']);
    }
    authorize($db, $deviceId, $role, $token);
    $recipientRole = $role === 'parent' ? 'child' : 'parent';
    $statement = $db->prepare(
        'INSERT INTO relay_messages (device_id, recipient_role, payload, expires_at)
         VALUES (?, ?, ?, UTC_TIMESTAMP() + INTERVAL 24 HOUR)'
    );
    $statement->execute([$deviceId, $recipientRole, $payload]);
    reply(200, ['messageId' => (string)$db->lastInsertId()]);
}

if ($action === 'message_poll') {
    $deviceId = requiredString($body, 'deviceId', 64);
    $role = requiredString($body, 'role', 8);
    $token = requiredString($body, 'token', 128);
    if (!preg_match('/^[a-f0-9-]{36}$/i', $deviceId)) {
        reply(400, ['error' => 'Invalid device ID']);
    }
    authorize($db, $deviceId, $role, $token);
    $statement = $db->prepare(
        'SELECT id, payload, UNIX_TIMESTAMP(created_at) * 1000 AS created_at_millis
         FROM relay_messages
         WHERE device_id = ? AND recipient_role = ? AND expires_at > UTC_TIMESTAMP()
         ORDER BY id ASC LIMIT 100'
    );
    $statement->execute([$deviceId, $role]);
    reply(200, ['messages' => $statement->fetchAll()]);
}

if ($action === 'message_ack') {
    $deviceId = requiredString($body, 'deviceId', 64);
    $role = requiredString($body, 'role', 8);
    $token = requiredString($body, 'token', 128);
    $messageId = filter_var($body['messageId'] ?? null, FILTER_VALIDATE_INT);
    if (!preg_match('/^[a-f0-9-]{36}$/i', $deviceId) || $messageId === false || $messageId < 1) {
        reply(400, ['error' => 'Invalid message acknowledgement']);
    }
    authorize($db, $deviceId, $role, $token);
    $statement = $db->prepare(
        'DELETE FROM relay_messages WHERE id = ? AND device_id = ? AND recipient_role = ?'
    );
    $statement->execute([$messageId, $deviceId, $role]);
    reply(200, ['acknowledged' => $statement->rowCount() === 1]);
}

reply(400, ['error' => 'Unknown action']);
