package dash;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;

public final class ModrinthServiceTest {
    private ModrinthServiceTest() {
    }

    public static void run() {
        selectsExactLoaderVersionAndArtifact();
        rejectsWrongPatchAndUnverifiedFiles();
    }

    private static void selectsExactLoaderVersionAndArtifact() {
        JsonArray versions = JsonParser.parseString("""
                [
                  {
                    "id":"wrong-loader","version_number":"9.0","version_type":"release",
                    "date_published":"2026-08-31T12:00:00Z",
                    "loaders":["fabric"],"game_versions":["1.21.4"],
                    "files":[{"filename":"forgedash-mc1.21.4-9.0.jar","url":"https://cdn.modrinth.com/wrong.jar","primary":true,
                      "hashes":{"sha512":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","sha1":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}]
                  },
                  {
                    "id":"right","version_number":"4.0","version_type":"release",
                    "date_published":"2026-08-30T12:00:00Z",
                    "loaders":["neoforge"],"game_versions":["1.21.4"],
                    "files":[
                      {"filename":"forgedash-mc1.21.5-4.0.jar","url":"https://cdn.modrinth.com/wrong-patch.jar","primary":true,
                       "hashes":{"sha512":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","sha1":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}},
                      {"filename":"forgedash-mc1.21.4-4.0.jar","url":"https://cdn.modrinth.com/right.jar","primary":false,
                       "hashes":{"sha512":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc","sha1":"cccccccccccccccccccccccccccccccccccccccc"}}
                    ]
                  }
                ]
                """).getAsJsonArray();

        ModrinthService.ProjectJarFile selected = ModrinthService.selectCompatibleProjectJar(
                versions, "neoforge", "1.21.4", "forgedash").orElseThrow();
        check("right".equals(selected.versionId()), "the exact NeoForge Modrinth version must be selected");
        check("forgedash-mc1.21.4-4.0.jar".equals(selected.fileName()),
                "an exact Minecraft artifact must beat a primary artifact for another patch");
    }

    private static void rejectsWrongPatchAndUnverifiedFiles() {
        JsonArray versions = JsonParser.parseString("""
                [{
                  "id":"bad","version_number":"4.0","version_type":"release",
                  "date_published":"2026-08-31T12:00:00Z",
                  "loaders":["neoforge"],"game_versions":["1.21.4"],
                  "files":[
                    {"filename":"forgedash-mc1.21.5-4.0.jar","url":"https://cdn.modrinth.com/wrong.jar","primary":true,
                     "hashes":{"sha512":"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd","sha1":"dddddddddddddddddddddddddddddddddddddddd"}},
                    {"filename":"forgedash-mc1.21.4-4.0.jar","url":"https://cdn.modrinth.com/unverified.jar","primary":false,"hashes":{}}
                  ]
                }]
                """).getAsJsonArray();

        check(ModrinthService.selectCompatibleProjectJar(
                versions, "neoforge", "1.21.4", "forgedash").isEmpty(),
                "wrong-patch and unverified Modrinth files must not be installed");
        check(ModrinthService.selectCompatibleProjectJar(
                versions, "fabric", "1.21.4", "forgedash").isEmpty(),
                "a mismatched loader must not be accepted");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
