<?php
declare(strict_types=1);

require_once __DIR__ . '/db.php';
require_once __DIR__ . '/session_bootstrap.php';
require_once __DIR__ . '/../lib/share_access.php';

header('Content-Type: application/json; charset=utf-8');

try {
	$userId = require_login();

	$raw = file_get_contents('php://input');
	$data = json_decode($raw, true);

	if (!is_array($data) || !isset($data['id'])) {
		http_response_code(400);
		echo json_encode(['error' => 'id fehlt'], JSON_UNESCAPED_UNICODE);
		exit;
	}

	$recipeId = (int)$data['id'];
	$shareToken = trim((string)($data['share_token'] ?? ''));
	$collectionToken = trim((string)($data['collection_token'] ?? ''));
	if ($recipeId <= 0) {
		http_response_code(400);
		echo json_encode(['error' => 'Ungültige Rezept-ID'], JSON_UNESCAPED_UNICODE);
		exit;
	}

	$db = get_db();

	// Originalrezept holen
	$stmt = $db->prepare('SELECT * FROM recipes WHERE id = :id');
	$stmt->execute([':id' => $recipeId]);
	$recipe = $stmt->fetch(PDO::FETCH_ASSOC);

	if (!$recipe) {
		http_response_code(404);
		echo json_encode(['error' => 'Rezept nicht gefunden'], JSON_UNESCAPED_UNICODE);
		exit;
	}

	// Wenn bereits eigenes Rezept -> nichts tun
	if ((int)$recipe['owner_id'] === $userId) {
		echo json_encode([
			'success'      => true,
			'imported'     => false,
			'message'      => 'Rezept gehört bereits Dir.',
			'new_recipe_id'=> null,
		], JSON_UNESCAPED_UNICODE);
		return;
	}

	if (!brassica_user_can_access_recipe($db, $recipeId, $userId, $shareToken, $collectionToken)) {
		http_response_code(404);
		echo json_encode(['error' => 'Rezept nicht gefunden.'], JSON_UNESCAPED_UNICODE);
		exit;
	}

	$result = \Brassica\Sync\RecipeState::atomic($db, fn() =>
        \Brassica\Sync\SharedImport::copy($db,$userId,$recipeId,$data['choices'][$recipeId] ?? []));
    echo json_encode(['success'=>true] + $result, JSON_UNESCAPED_UNICODE);
} catch (Throwable $e) {
	if (isset($db) && $db instanceof PDO && $db->inTransaction()) {
		$db->rollBack();
	}
	http_response_code(500);
	echo json_encode([
		'error'   => 'Interner Fehler beim Kopieren.',
		'message' => $e->getMessage(),
	], JSON_UNESCAPED_UNICODE);
}