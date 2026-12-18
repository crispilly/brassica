<?php
declare(strict_types=1);

namespace Brassica\Sync;

use Brassica\Http\SyncController;
use PDO;

final class SharedImport
{
    /** Call under a write transaction, after checking the share or collection token. */
    public static function copy(PDO $db, int $uid, int $id, array $choice): array
    {
        $row = $db->query('SELECT * FROM recipes WHERE id='.$id)->fetch();
        if (!$row || (int)$row['owner_id'] === $uid) return ['imported'=>false, 'message'=>'Rezept gehört bereits Dir.'];
        $info = SyncController::describe($db,$row);
        $origin = RecipeState::instance($db).':'.$info['uuid'];
        $stmt = $db->prepare('SELECT rid FROM recipe_state WHERE owner=? AND origin=? AND deleted=0 ORDER BY rid');
        $stmt->execute([$uid,$origin]);
        $copies = [];
        foreach ($stmt->fetchAll(PDO::FETCH_COLUMN) as $rid) {
            $copy = SyncController::info($db,(int)$rid);
            if ($copy['sourceVersion'] >= $info['revision']) {
                return ['imported'=>false, 'duplicate'=>true, 'message'=>'Diese Version des Rezepts ist bereits vorhanden.'];
            }
            $copies[$rid] = $copy;
        }
        $target = $copies[(int)($choice['target'] ?? 0)] ?? null;
        if ($copies && (($choice['version'] ?? 0) !== $info['revision'] ||
            (empty($choice['additional']) && (!$target || $target['revision'] !== ($choice['revision'] ?? 0))))) {
            return ['imported'=>false, 'ask'=>[
                'id'=>$id, 'title'=>$info['title'], 'version'=>$info['revision'],
                'copies'=>array_values(array_map(static fn($c)=>[
                    'id'=>$c['recipeId'],'revision'=>$c['revision'],'version'=>$c['sourceVersion'],
                    'edited'=>$c['importedHash'] !== $c['syncHash']
                ],$copies))
            ]];
        }
        $data = SyncController::exportData($row,$info['categories']);
        $item = ['uuid'=>$target['uuid'] ?? bin2hex(random_bytes(16)), 'data'=>$data,
            'baseHash'=>$target['syncHash'] ?? '', 'baseRevision'=>$target['revision'] ?? 0,
            'origin'=>$origin, 'sourceId'=>$id, 'sourceVersion'=>$info['revision'], 'removeImage'=>true];
        if ($row['image_path']) {
            $file = legacy_image_file($row['image_path']);
            $item['imageBase64'] = base64_encode(file_get_contents($file));
            $item['imageName'] = basename($file);
        }
        $created = SyncController::upsert($db,$uid,$item);
        return ['imported'=>true, 'new_recipe_id'=>$created['recipeId']];
    }
}
