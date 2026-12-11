<?php
declare(strict_types=1);

// Сайт передаёт только случайные идентификаторы браузера и просмотра.
// Состояние и конфигурация лежат рядом с public_html, вне HTTP-корня.
header('Content-Type: application/json; charset=utf-8');
header('Cache-Control: no-store');
header('X-Content-Type-Options: nosniff');

final class BadRequest extends RuntimeException {}

function response(array $value, int $status = 200): never {
    http_response_code($status);
    echo json_encode($value, JSON_THROW_ON_ERROR | JSON_UNESCAPED_UNICODE);
    exit;
}

function document(string $file): array {
    $text = is_file($file) ? file_get_contents($file, false, null, 0, 262144) : false;
    if ($text === false) return [];
    $decoded = json_decode($text, true, 16, JSON_THROW_ON_ERROR);
    return is_array($decoded) ? $decoded : [];
}

function db(string $directory): PDO {
    if (!is_dir($directory) && !@mkdir($directory, 0700) && !is_dir($directory)) {
        throw new RuntimeException('Storage unavailable');
    }
    $root = realpath(dirname(__DIR__));
    $actual = realpath($directory);
    if ($root === false || $actual !== $directory || $actual === $root || str_starts_with($actual, $root . '/')) {
        throw new RuntimeException('Invalid storage');
    }
    $file = $directory . '/activity.sqlite';
    if (is_link($file)) throw new RuntimeException('Invalid database');
    umask(0077);
    $db = new PDO('sqlite:' . $file, null, null, [PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION]);
    $db->exec('PRAGMA busy_timeout = 4000');
    $db->exec(<<<'SQL'
        CREATE TABLE IF NOT EXISTS visitors (id TEXT PRIMARY KEY, first_hour TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS visits (id TEXT PRIMARY KEY, visitor TEXT NOT NULL, page TEXT NOT NULL, started INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS visit_sections (visit TEXT NOT NULL, section TEXT NOT NULL, total INTEGER NOT NULL, PRIMARY KEY (visit, section));
        CREATE TABLE IF NOT EXISTS viewing (hour TEXT NOT NULL, page TEXT NOT NULL, section TEXT NOT NULL,
            visitor TEXT NOT NULL, millis INTEGER NOT NULL, PRIMARY KEY (hour, page, section, visitor));
        CREATE TABLE IF NOT EXISTS page_totals (page TEXT PRIMARY KEY, millis INTEGER NOT NULL);
        CREATE INDEX IF NOT EXISTS viewing_recent_page ON viewing(page, hour DESC);
        CREATE TABLE IF NOT EXISTS messages (id TEXT PRIMARY KEY, created INTEGER NOT NULL, content TEXT NOT NULL,
            delivery TEXT NOT NULL DEFAULT 'pending', retry_at INTEGER NOT NULL DEFAULT 0);
        CREATE INDEX IF NOT EXISTS messages_recent ON messages(created DESC);
        SQL);
    return $db;
}

function query(PDO $db, string $sql, array $parameters = []): PDOStatement {
    $statement = $db->prepare($sql);
    $statement->execute($parameters);
    return $statement;
}

function transaction(PDO $db, callable $action): mixed {
    $db->exec('BEGIN IMMEDIATE');
    try {
        $result = $action();
        $db->exec('COMMIT');
        return $result;
    } catch (Throwable $e) {
        $db->exec('ROLLBACK');
        throw $e;
    }
}

function input(array $manifest): array {
    $origin = $_SERVER['HTTP_ORIGIN'] ?? '';
    if ($origin !== ($manifest['origin'] ?? null)) throw new BadRequest('origin');
    if (!str_starts_with(strtolower($_SERVER['CONTENT_TYPE'] ?? ''), 'application/json')) {
        throw new BadRequest('content_type');
    }
    $raw = file_get_contents('php://input', false, null, 0, 16385);
    if ($raw === false || strlen($raw) > 16384) throw new BadRequest('size');
    $data = json_decode($raw, true, 8, JSON_THROW_ON_ERROR);
    if (!is_array($data)) throw new BadRequest('body');
    return $data;
}

function token(mixed $value): string {
    if (!is_string($value) || !preg_match('/\A[a-f0-9]{32}\z/', $value)) throw new BadRequest('identifier');
    return $value;
}

function route(mixed $value, array $pages): string {
    if (!is_string($value) || !array_key_exists($value, $pages)) throw new BadRequest('page');
    return $value;
}

function stats(PDO $db, string $page): array {
    return ['visitors' => (int)$db->query('SELECT COUNT(*) FROM visitors')->fetchColumn(),
        'milliseconds' => (int)query($db, 'SELECT millis FROM page_totals WHERE page=?', [$page])->fetchColumn()];
}

function activity(PDO $db, array $data, array $pages): array {
    $visitor = token($data['visitor'] ?? null);
    $visit = token($data['visit'] ?? null);
    $page = route($data['page'] ?? null, $pages);
    $times = $data['sections'] ?? null;
    $labels = $pages[$page];
    if (!is_array($times) || count($times) > count($labels)) throw new BadRequest('sections');
    foreach ($times as $section => $total) {
        if (!is_string($section) || !array_key_exists($section, $labels)
            || !is_int($total) || $total < 0 || $total > 86400000) throw new BadRequest('duration');
    }
    $now = time();
    $hour = gmdate('Y-m-d\TH:00\Z', $now);
    transaction($db, function () use ($db, $visitor, $visit, $page, $times, $labels, $now, $hour) {
        query($db, 'INSERT OR IGNORE INTO visitors VALUES (?,?)', [$visitor, $hour]);
        query($db, 'INSERT OR IGNORE INTO visits VALUES (?,?,?,?)', [$visit, $visitor, $page, $now]);
        $row = query($db, 'SELECT visitor,page,started FROM visits WHERE id=?', [$visit])->fetch(PDO::FETCH_ASSOC);
        if ($row['visitor'] !== $visitor || $row['page'] !== $page) throw new BadRequest('visit');
        $previous = query($db, 'SELECT section,total FROM visit_sections WHERE visit=?', [$visit])->fetchAll(PDO::FETCH_KEY_PAIR);
        $totalNow = array_sum($previous);
        $remaining = max(0, ($now - (int)$row['started'] + 10) * 1000 - $totalNow);
        $sum = 0;
        foreach ($times as $section => $total) {
            $delta = min($remaining, $total - (int)($previous[$section] ?? 0));
            if ($delta <= 0) continue;
            $remaining -= $delta;
            $sum += $delta;
            query($db, 'INSERT INTO visit_sections VALUES (?,?,?) ON CONFLICT(visit,section) DO UPDATE SET total=total+excluded.total',
                [$visit, $section, $delta]);
            query($db, 'INSERT INTO viewing VALUES (?,?,?,?,?) ON CONFLICT(hour,page,section,visitor) DO UPDATE SET millis=millis+excluded.millis',
                [$hour, $page, $labels[$section], $visitor, $delta]);
        }
        if ($sum > 0) query($db, 'INSERT INTO page_totals VALUES (?,?) ON CONFLICT(page) DO UPDATE SET millis=millis+excluded.millis', [$page, $sum]);
    });
    return stats($db, $page);
}

function telegram(PDO $db, array $settings): void {
    $key = $settings['telegram_bot_token'] ?? '';
    $chat = $settings['telegram_chat_id'] ?? '';
    if (!function_exists('curl_init') || !is_string($key) || !preg_match('/\A[0-9]+:[A-Za-z0-9_-]+\z/', $key)
        || !preg_match('/\A-?[0-9]+\z/', (string)$chat)) return;
    $now = time();
    $message = transaction($db, function () use ($db, $now) {
        $row = query($db, "SELECT id,content FROM messages WHERE delivery <> 'sent' AND retry_at <= ? ORDER BY created LIMIT 1", [$now])
            ->fetch(PDO::FETCH_ASSOC);
        if ($row) query($db, "UPDATE messages SET delivery='sending', retry_at=? WHERE id=?", [$now + 90, $row['id']]);
        return $row;
    });
    if (!$message) return;
    $curl = curl_init('https://api.telegram.org/bot' . $key . '/sendMessage');
    curl_setopt_array($curl, [CURLOPT_POST => true, CURLOPT_RETURNTRANSFER => true, CURLOPT_CONNECTTIMEOUT => 2,
        CURLOPT_TIMEOUT => 4, CURLOPT_FOLLOWLOCATION => false, CURLOPT_HTTPHEADER => ['Content-Type: application/json'],
        CURLOPT_POSTFIELDS => json_encode(['chat_id' => $chat, 'text' => 'Обращение с dpsmpx.com #' . substr($message['id'], 0, 8) . "\n\n" . $message['content'],
            'link_preview_options' => ['is_disabled' => true]], JSON_THROW_ON_ERROR | JSON_UNESCAPED_UNICODE)]);
    $raw = curl_exec($curl);
    $result = is_string($raw) ? json_decode($raw, true) : null;
    if (($result['ok'] ?? false) === true) {
        query($db, "UPDATE messages SET delivery='sent' WHERE id=?", [$message['id']]);
    } else {
        query($db, "UPDATE messages SET delivery='pending', retry_at=? WHERE id=?", [$now + 240, $message['id']]);
    }
}

function contact(PDO $db, array $data): string {
    $id = token($data['message'] ?? null);
    $text = $data['text'] ?? null;
    if (!is_string($text) || strlen($text) > 7200 || !preg_match('/\A.{8,1800}\z/us', trim($text))
        || !empty($data['fax'])) throw new BadRequest('message');
    $text = trim($text);
    return transaction($db, function () use ($db, $id, $text) {
        $prior = query($db, 'SELECT content FROM messages WHERE id=?', [$id])->fetchColumn();
        if ($prior !== false) {
            if ($prior !== $text) throw new BadRequest('message_id');
            return $id;
        }
        if ((int)query($db, 'SELECT COUNT(*) FROM messages WHERE created>=?', [time() - 60])->fetchColumn() >= 20) {
            throw new BadRequest('try_later');
        }
        query($db, 'INSERT INTO messages(id, created, content) VALUES (?,?,?)', [$id, time(), $text]);
        return $id;
    });
}

function appKey(string $file): bool {
    $marker = "smi-site-access/v1\n";
    return !is_link($file) && is_file($file) && filesize($file) === strlen($marker)
        && file_get_contents($file, false, null, 0, strlen($marker) + 1) === $marker;
}

function authorAccess(string $directory, array $settings, mixed $authorization): bool {
    if (!is_string($authorization) || !preg_match('/\ABearer ([a-f0-9]{64})\z/', $authorization, $match)) return false;
    $legacy = $settings['token'] ?? '';
    if (is_string($legacy) && hash_equals($legacy, $match[1])) return true;
    $keys = $directory . '/app-keys';
    return !is_link($keys) && appKey($keys . '/' . hash('sha256', $match[1]) . '.key');
}

function mayReceive(string $directory, array $settings): bool {
    $legacy = $settings['token'] ?? '';
    if (is_string($legacy) && preg_match('/\A[a-f0-9]{64}\z/', $legacy)) return true;
    $keys = $directory . '/app-keys';
    if (!is_dir($keys) || is_link($keys)) return false;
    foreach (new FilesystemIterator($keys) as $entry) {
        if (preg_match('/\A[a-f0-9]{64}\.key\z/', $entry->getFilename()) && appKey($entry->getPathname())) return true;
    }
    return false;
}

try {
    $manifest = document(__DIR__ . '/pages.json');
    $pages = $manifest['pages'] ?? [];
    $retry = PHP_SAPI === 'cli' && ($argv[1] ?? '') === 'retry-contact';
    $operation = $retry ? 'retry' : ($_GET['op'] ?? '');
    $method = $_SERVER['REQUEST_METHOD'] ?? '';
    if (!$retry) {
        if (!in_array($operation, ['stats', 'activity', 'contact', 'inbox', 'report', 'access'], true)) response(['error' => 'not_found'], 404);
        if ($method !== (in_array($operation, ['activity', 'contact'], true) ? 'POST' : 'GET')) response(['error' => 'method'], 405);
    }
    if (in_array($operation, ['stats', 'activity', 'report'], true) && empty($manifest['analytics'])) response(['error' => 'not_found'], 404);
    if (in_array($operation, ['contact', 'inbox', 'retry'], true) && empty($manifest['contact'])) response(['error' => 'not_found'], 404);
    $parent = realpath(dirname(__DIR__, 2));
    if ($parent === false) throw new RuntimeException('Invalid root');
    $directory = $parent . '/.smi-state';
    if (is_link($directory)) throw new RuntimeException('Invalid storage');
    $settings = in_array($operation, ['contact', 'inbox', 'report', 'retry', 'access'], true) ? document($directory . '/config.json') : [];
    if ($operation === 'contact' && !mayReceive($directory, $settings)) response(['error' => 'service_unavailable'], 503);
    if (in_array($operation, ['inbox', 'report', 'access'], true)) {
        $authorization = $_SERVER['HTTP_AUTHORIZATION'] ?? $_SERVER['REDIRECT_HTTP_AUTHORIZATION'] ?? '';
        if (!authorAccess($directory, $settings, $authorization)) response(['error' => 'unauthorized'], 401);
    }
    if ($operation === 'access') response(['connected' => true, 'analytics' => !empty($manifest['analytics']), 'contact' => !empty($manifest['contact'])]);
    $payload = $method === 'POST' ? input($manifest) : [];
    $db = db($directory);
    switch ($operation) {
        case 'retry':
            telegram($db, $settings);
            exit(0);
        case 'stats': response(stats($db, route($_GET['page'] ?? null, $pages)));
        case 'activity': response(activity($db, $payload, $pages));
        case 'contact':
            $id = contact($db, $payload);
            try { telegram($db, $settings); } catch (Throwable $ignored) { /* Сообщение уже в ящике. */ }
            response(['id' => $id], 201);
        case 'inbox':
            try { telegram($db, $settings); } catch (Throwable $ignored) { /* Следующая проверка повторит доставку. */ }
            $before = isset($_GET['before']) ? token($_GET['before']) : '';
            $messages = query($db, 'SELECT id,created,content,delivery FROM messages
                WHERE ? = \'\' OR (created,id) < (SELECT created,id FROM messages WHERE id=?)
                ORDER BY created DESC,id DESC LIMIT 51', [$before, $before])->fetchAll(PDO::FETCH_ASSOC);
            $next = null;
            if (count($messages) > 50) {
                array_pop($messages);
                $next = $messages[49]['id'];
            }
            response(['messages' => $messages, 'before' => $next]);
        case 'report':
            if (!isset($_GET['page'])) response(['pages' => array_keys($pages)]);
            $page = route($_GET['page'] ?? null, $pages);
            $since = gmdate('Y-m-d\T00:00\Z', time() - 6 * 86400);
            $visitor = isset($_GET['visitor']) ? token($_GET['visitor']) : '';
            $rows = query($db, 'SELECT hour,section,SUM(millis) AS milliseconds, COUNT(*) AS visitors FROM viewing
                WHERE page=? AND hour>=? AND (? = \'\' OR visitor=?) GROUP BY hour,section
                ORDER BY hour DESC, milliseconds DESC LIMIT 300', [$page, $since, $visitor, $visitor]);
            $sections = query($db, 'SELECT section,SUM(millis) AS milliseconds, COUNT(DISTINCT visitor) AS visitors FROM viewing
                WHERE page=? AND hour>=? AND (? = \'\' OR visitor=?) GROUP BY section
                ORDER BY milliseconds DESC LIMIT 100', [$page, $since, $visitor, $visitor]);
            $recent = query($db, 'SELECT DISTINCT viewing.visitor, visitors.first_hour FROM viewing
                JOIN visitors ON visitors.id=viewing.visitor WHERE page=? AND hour>=?
                ORDER BY visitors.first_hour DESC, viewing.visitor LIMIT 100', [$page, $since]);
            response(['page' => $page, 'visitor' => $visitor, 'totals' => stats($db, $page),
                'sections' => $sections->fetchAll(PDO::FETCH_ASSOC), 'hours' => $rows->fetchAll(PDO::FETCH_ASSOC),
                'recent' => $recent->fetchAll(PDO::FETCH_ASSOC)]);
    }
} catch (BadRequest | JsonException $e) {
    response(['error' => $e instanceof BadRequest ? $e->getMessage() : 'invalid_json'], $e->getMessage() === 'try_later' ? 429 : 400);
} catch (Throwable $e) {
    if (PHP_SAPI === 'cli') {
        fwrite(STDERR, "Temporary contact service error\n");
        exit(1);
    }
    response(['error' => 'service_unavailable'], 503);
}
