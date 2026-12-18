<?php
declare(strict_types=1);

namespace Brassica\Sync;

use PDO;
use RuntimeException;
use Throwable;

/** Per-installation identity, revisions and deletion history. Never part of a Broccoli file. */
final class RecipeState
{
    public static function install(PDO $db): void
    {
        $db->exec('PRAGMA busy_timeout=5000');
        if (!$db->query("SELECT 1 FROM sqlite_master WHERE name='recipes'")->fetchColumn()) return;
        $db->exec(<<<'SQL'
CREATE TABLE IF NOT EXISTS brassica_instance (id INTEGER PRIMARY KEY, server TEXT NOT NULL);
INSERT OR IGNORE INTO brassica_instance VALUES(1,lower(hex(randomblob(16))));
CREATE TABLE IF NOT EXISTS recipe_state (
 uuid TEXT PRIMARY KEY, owner INTEGER NOT NULL, rid INTEGER NOT NULL,
 revision INTEGER NOT NULL, digest TEXT NOT NULL, deleted INTEGER NOT NULL DEFAULT 0,
 origin TEXT, source_id INTEGER, source_version INTEGER, imported_hash TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS one_copy ON recipe_state(owner,origin,source_version) WHERE deleted=0;
CREATE INDEX IF NOT EXISTS state_by_owner ON recipe_state(owner,deleted);
CREATE TRIGGER IF NOT EXISTS assign_recipe_uuid AFTER INSERT ON recipes
 WHEN NEW.uuid IS NULL OR NEW.uuid='' BEGIN
 UPDATE recipes SET uuid=lower(hex(randomblob(16))) WHERE id=NEW.id;
END;
CREATE TRIGGER IF NOT EXISTS track_recipe_delete AFTER DELETE ON recipes BEGIN
 INSERT INTO recipe_state(uuid,owner,rid,revision,digest,deleted)
 SELECT OLD.uuid,OLD.owner_id,OLD.id,1,'',1 WHERE OLD.uuid IS NOT NULL AND OLD.owner_id IS NOT NULL
 ON CONFLICT(uuid) DO UPDATE SET deleted=1,revision=revision+1;
 DELETE FROM recipe_categories WHERE recipe_id=OLD.id;
 DELETE FROM collection_recipes WHERE recipe_id=OLD.id;
 DELETE FROM recipe_shares WHERE recipe_id=OLD.id;
END;
UPDATE recipes SET uuid=lower(hex(randomblob(16))) WHERE uuid IS NULL OR uuid='';
SQL);
    }

    public static function atomic(PDO $db, callable $work): mixed
    {
        $db->exec('BEGIN IMMEDIATE');
        try {
            $result = $work();
            $db->exec('COMMIT');
            return $result;
        } catch (Throwable $e) {
            $db->exec('ROLLBACK');
            throw $e;
        }
    }

    public static function conflict(string $reason = 'Rezept inzwischen geändert. Bitte die Vorschau neu laden.'): never
    {
        http_response_code(409);
        throw new RuntimeException($reason);
    }

    public static function get(PDO $db, string $uuid): ?array
    {
        $stmt = $db->prepare('SELECT * FROM recipe_state WHERE uuid=?');
        $stmt->execute([$uuid]);
        return $stmt->fetch() ?: null;
    }

    public static function instance(PDO $db): string
    {
        return (string)$db->query('SELECT server FROM brassica_instance WHERE id=1')->fetchColumn();
    }

    public static function record(PDO $db, array $row, string $digest, ?array $source): array
    {
        $uuid = $row['uuid'];
        $old = self::get($db, $uuid);
        $origin = $source['origin'] ?? $old['origin'] ?? null;
        $version = $source['sourceVersion'] ?? $old['source_version'] ?? null;
        $sourceId = $source['sourceId'] ?? $old['source_id'] ?? null;
        if ($old && !$old['deleted'] && $old['digest'] === $digest &&
            $old['origin'] === $origin && (int)$old['source_version'] === (int)$version) return $old;
        if ($origin !== null) {
            if (!preg_match('/^[a-f0-9]{32}:[a-f0-9-]{32,36}$/iD', $origin) || (int)$version < 1 || (int)$sourceId < 1)
                throw new RuntimeException('Ungültige Herkunft.');
            if (!empty($old['origin']) && ($origin !== $old['origin'] || $version < $old['source_version']))
                self::conflict('Die Herkunft oder Version hat sich geändert.');
            $stmt = $db->prepare('SELECT rid FROM recipe_state WHERE owner=? AND origin=? AND source_version=? AND uuid<>? AND deleted=0');
            $stmt->execute([$row['owner_id'], $origin, $version, $uuid]);
            if ($stmt->fetchColumn()) self::conflict('Diese Version des Rezepts ist bereits vorhanden.');
        }
        $imported = ($old['source_version'] ?? null) == $version ? ($old['imported_hash'] ?? null) : ($source['importedHash'] ?? $digest);
        $stmt = $db->prepare('INSERT INTO recipe_state(uuid,owner,rid,revision,digest,origin,source_id,source_version,imported_hash)
            VALUES(?,?,?,1,?,?,?,?,?) ON CONFLICT(uuid) DO UPDATE SET
            rid=excluded.rid,revision=revision+1,digest=excluded.digest,deleted=0,origin=excluded.origin,
            source_id=excluded.source_id,source_version=excluded.source_version,imported_hash=excluded.imported_hash');
        $stmt->execute([$uuid,$row['owner_id'],$row['id'],$digest,$origin,$sourceId,$version,$imported]);
        return self::get($db, $uuid);
    }

    public static function label(PDO $db, int $id): string
    {
        $info = \Brassica\Http\SyncController::info($db,$id);
        $text = '#'.$id.' · Version '.$info['revision'];
        if ($info['origin']) $text .= ' · Original #'.$info['sourceId'].' · Version '.$info['sourceVersion'];
        return $text;
    }

    public static function fields(array $s): array
    {
        return ['uuid'=>$s['uuid'], 'recipeId'=>(int)$s['rid'], 'revision'=>(int)$s['revision'],
            'deleted'=>(bool)$s['deleted'], 'origin'=>$s['origin'], 'sourceId'=>$s['source_id'],
            'sourceVersion'=>$s['source_version'], 'importedHash'=>$s['imported_hash'],
            'syncHash'=>$s['deleted'] ? 'deleted-'.$s['revision'] : $s['digest']];
    }
}
