package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path

/**
 * A model codec that keeps a model as it is given: it answers the model and graph IRIs it finds and pins a sealed set by
 * its index, as the platform's codec does, and finds nothing to report. The routes that need a codec run with it; what
 * the kernel makes of a model is not what the suites that use it check, so they need neither the kernel nor la-gram.
 *
 * It records no changes for History, unless a test gives it the list of the next change with [recordNext], and no names
 * of a model, unless a test gives it the names with [nameModels]. A model that says `urn:breaks-a-rule` is one that breaks
 * a rule of its metamodel, and one that says `urn:too-large` takes more memory than the codec may use.
 */
internal class PassThroughCodec(private val folder: Path) {
    val entry: Path = folder.resolve("model-codec.cjs").also { Files.writeString(it, SCRIPT) }

    /**
     * Gives the codec the list of changes to answer for the next change that asks for one, in the form the codec writes
     * it. The codec answers it once.
     */
    fun recordNext(changes: String) {
        Files.writeString(folder.resolve(NEXT_CHANGES), changes)
    }

    /**
     * Gives the codec the names to answer for every model that it validates from now on, in the form the codec writes
     * them. With `null` it answers without names, as a codec does that does not know them.
     */
    fun nameModels(names: String?) {
        if (names == null) Files.deleteIfExists(folder.resolve(NAMES)) else Files.writeString(folder.resolve(NAMES), names)
    }

    private companion object {
        const val NEXT_CHANGES = "changes-next.json"
        const val NAMES = "names.json"

        val SCRIPT = """
            'use strict';
            const fs = require('node:fs');
            const path = require('node:path');
            const crypto = require('node:crypto');
            const sha256 = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
            const BUNDLED = sha256('pass-through bundled assets');
            const ROLES = ['model', 'semantic', 'views', 'provenance'];
            const NEXT_CHANGES = path.join(__dirname, '$NEXT_CHANGES');
            const NAMES = path.join(__dirname, '$NAMES');

            // A sealed set is pinned by its index, once every document has the SHA-256 the index gives it.
            function pin(directory, bundleId) {
              if (bundleId === 'la-gram-bundled') return BUNDLED;
              const index = fs.readFileSync(path.join(directory, bundleId + '.json'));
              for (const document of JSON.parse(index.toString('utf8')).documents) {
                if (sha256(fs.readFileSync(path.join(directory, document.path))) !== document.sha256)
                  throw new Error('A sealed metamodel document failed its SHA-256 check.');
              }
              return sha256('pass-through\n' + bundleId + '\n' + sha256(index));
            }

            function answer(request) {
              if (request.describe) return { bundledAssetsSha256: BUNDLED, earlierBundledAssetsSha256: [] };
              const assetBundle = { id: request.bundleId, sha256: pin(request.bundleDirectory, request.bundleId) };
              if (request.inspect) {
                const index = JSON.parse(fs.readFileSync(path.join(request.bundleDirectory, request.bundleId + '.json'), 'utf8'));
                return { assetBundle, bundledAssetsSha256: BUNDLED,
                  metamodels: [{ iri: index.documents[0].iri, name: 'Boundary', version: '1.0' }] };
              }
              const input = fs.readFileSync(request.input, 'utf8');
              if (input.includes('urn:too-large')) process.exit(134);
              const namespace = /<([^<>\s]*\/)graph\/model>/.exec(input)[1];
              fs.writeFileSync(request.output, input);
              const converted = { assetBundle, bundledAssetsSha256: BUNDLED, modelIri: namespace + 'model',
                graphs: Object.fromEntries(ROLES.map(role => [role, namespace + 'graph/' + role])) };
              if (request.reportValidation) converted.validation = input.includes('urn:breaks-a-rule')
                ? { blocked: true, findings: [{ severity: 'Violation', message: 'Less than 1 values', focusNode: namespace + 'cart' }] }
                : { blocked: false, findings: [] };
              if (request.validate && fs.existsSync(NAMES)) converted.names = JSON.parse(fs.readFileSync(NAMES, 'utf8'));
              // The list a test gave for this change, written where the request asks, as the codec writes its own.
              if (request.changes && fs.existsSync(NEXT_CHANGES)) {
                const changes = fs.readFileSync(NEXT_CHANGES);
                fs.rmSync(NEXT_CHANGES);
                fs.writeFileSync(request.changes, changes);
                converted.changes = JSON.parse(changes.toString('utf8')).length;
              }
              return converted;
            }

            process.stdout.write(JSON.stringify(answer(JSON.parse(fs.readFileSync(process.argv[2], 'utf8')))));
        """.trimIndent() + "\n"
    }
}
