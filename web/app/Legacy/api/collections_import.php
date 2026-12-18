<?php
declare(strict_types=1);

require_once __DIR__ . '/db.php';
require_once __DIR__ . '/session_bootstrap.php';

header('Content-Type: application/json; charset=utf-8');

try {
	$userId = require_login();

	$raw = file_get_contents('php://input');
	$data = json_decode($raw, true);

	if (!is_array($data) || empty($data['token']) || !isset($data['ids']) || !is_array($data['ids'])) {
		http_response_code(400);
		echo json_encode(['error' => 'token oder ids fehlen/ungültig'], JSON_UNESCAPED_UNICODE);
		exit;
	}

	$token = trim((string)$data['token']);
	$ids   = array_values(array_unique(array_map('intval', $data['ids'])));
	$ids   = array_filter($ids, static fn (int $v) => $v > 0);

	if ($token === '' || empty($ids)) {
		http_response_code(400);
		echo json_encode(['error' => 'Ungültiger Token oder leere ID-Liste'], JSON_UNESCAPED_UNICODE);
		exit;
	}

	$db = get_db();

	// Sammlung bestimmen
	$stmtCol = $db->prepare('SELECT id FROM collections WHERE token = :token');
	$stmtCol->execute([':token' => $token]);
	$collection = $stmtCol->fetch(PDO::FETCH_ASSOC);

	if (!$collection) {
		http_response_code(404);
		echo json_encode(['error' => 'Sammlung nicht gefunden'], JSON_UNESCAPED_UNICODE);
		exit;
	}

	$collectionId = (int)$collection['id'];

	// Nur Rezepte importieren, die wirklich zur Sammlung gehören
	$placeholders = implode(',', array_fill(0, count($ids), '?'));
	$sqlValid = "SELECT recipe_id
	             FROM collection_recipes
	             WHERE collection_id = ?
	               AND recipe_id IN ($placeholders)";
	$stmtValid = $db->prepare($sqlValid);
	$stmtValid->execute(array_merge([$collectionId], $ids));

	$validIds = [];
	while ($row = $stmtValid->fetch(PDO::FETCH_ASSOC)) {
		$validIds[] = (int)$row['recipe_id'];
	}
	$validIds = array_values(array_unique($validIds));

	if (empty($validIds)) {
		echo json_encode([
			'success'        => false,
			'imported'       => 0,
			'skipped_own'    => 0,
			'skipped_missing'=> count($ids),
			'message'        => 'Keine passenden Rezepte in der Sammlung gefunden.',
		], JSON_UNESCAPED_UNICODE);
		return;
	}

	$db->beginTransaction();
    $db->exec('UPDATE brassica_instance SET id=id WHERE id=1');
    $result = ['success'=>true,'imported'=>0,'skipped_own'=>0,'duplicates'=>0];
    foreach ($validIds as $rid) {
        $item = \Brassica\Sync\SharedImport::copy($db,$userId,$rid,$data['choices'][$rid] ?? []);
        if (isset($item['ask'])) {
            $db->rollBack();
            echo json_encode($item);
            return;
        }
        $result[$item['imported'] ? 'imported' : (!empty($item['duplicate']) ? 'duplicates' : 'skipped_own')]++;
    }
    $db->commit();
    echo json_encode($result, JSON_UNESCAPED_UNICODE);
} catch (Throwable $e) {
	if (isset($db) && $db instanceof PDO && $db->inTransaction()) {
		$db->rollBack();
	}
	http_response_code(500);
	echo json_encode([
		'error'   => 'Interner Fehler beim Import.',
		'message' => $e->getMessage(),
	], JSON_UNESCAPED_UNICODE);
}
