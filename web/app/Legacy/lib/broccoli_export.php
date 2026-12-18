<?php
declare(strict_types=1);

/** Only portable Broccoli fields go in the JSON. QR clients can request the original image. */
function write_broccoli(ZipArchive $zip, string $jsonName, array $data, ?string $file, bool $original = false): void
{
    $portable = [];
    foreach (['title','description','directions','ingredients','notes','nutritionalValues','preparationTime','servings','source'] as $key) {
        $portable[$key] = (string)($data[$key] ?? '');
    }
    $portable['favorite'] = !empty($data['favorite']);
    $portable['categories'] = [];
    foreach (($data['categories'] ?? []) as $cat) {
        $name = trim((string)(is_array($cat) ? ($cat['name'] ?? '') : $cat));
        if ($name !== '') $portable['categories'][] = ['name'=>$name];
    }
    $jpeg = null;
    if ($file && is_file($file)) {
        $name = basename($file);
        $type = @getimagesize($file)[2] ?? null;
        if (!$original && $type !== null) {
            $name = pathinfo($name, PATHINFO_FILENAME).'.jpg';
            if ($type !== IMAGETYPE_JPEG) {
                if (!function_exists('imagecreatefromstring')) throw new RuntimeException('JPEG-Export benötigt PHP-GD.');
                $image = imagecreatefromstring(file_get_contents($file));
                if (!$image) throw new RuntimeException('Bild kann nicht gelesen werden.');
                ob_start();
                try {
                    if (!imagejpeg($image,null,95)) throw new RuntimeException('JPEG-Export fehlgeschlagen.');
                    $jpeg = ob_get_contents();
                } finally {
                    ob_end_clean();
                }
            }
        }
        $portable['imageName'] = $name;
    }
    $zip->addFromString($jsonName,json_encode($portable,JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR));
    if (isset($portable['imageName'])) {
        if ($jpeg !== null) $zip->addFromString($name,$jpeg);
        else $zip->addFile($file,$name);
    }
}
