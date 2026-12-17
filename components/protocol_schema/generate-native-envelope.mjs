import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {dirname, resolve} from 'node:path';

const [format, destination] = process.argv.slice(2);
const source = new URL('./src/main/openapi/minecraft-control-v0.json', import.meta.url);
const {components: {schemas}} = JSON.parse(await readFile(source, 'utf8'));
const selected = Object.entries(schemas).filter(([, schema]) => schema['x-native-envelope']);
const pkg = 'io.github.recrivenvi.minecraftprotocol.nativeprotocol';
const reference = schema => schema.$ref?.split('/').at(-1);

function javaType(schema) {
  if (reference(schema)) return reference(schema);
  if (schema['x-native-json']) return 'com.google.gson.JsonElement';
  switch (schema.type) {
    case 'string': return 'String';
    case 'integer': return schema.format === 'int64' ? 'Long' : 'Integer';
    case 'number': return 'Double';
    case 'boolean': return 'Boolean';
    case 'array': return 'java.util.List<' + javaType(schema.items) + '>';
    default: throw new Error('Unsupported Java schema: ' + JSON.stringify(schema));
  }
}

function zod(schema) {
  if (reference(schema)) return reference(schema) + 'Schema';
  if (schema['x-native-json']) return 'z.json()';
  if (schema.enum) return 'z.enum(' + JSON.stringify(schema.enum) + ')';
  switch (schema.type) {
    case 'string': return 'z.string()' + (schema.minLength === undefined ? '' : '.min(' + schema.minLength + ')');
    case 'integer':
    case 'number': {
      const bounds = schema.type === 'number' ? 'z.number()' : schema.format === 'int32' ? 'z.int32()' : 'z.int()';
      return bounds
        + (schema.minimum === undefined ? '' : '.min(' + schema.minimum + ')')
        + (schema.maximum === undefined ? '' : '.max(' + schema.maximum + ')');
    }
    case 'boolean': return 'z.boolean()';
    case 'array': return 'z.array(' + zod(schema.items) + ')';
    default: throw new Error('Unsupported TypeScript schema: ' + JSON.stringify(schema));
  }
}

async function emit(path, text) {
  await mkdir(dirname(path), {recursive:true});
  await writeFile(path, text + '\n', 'utf8');
}

if (format === 'java') {
  const path = resolve(destination, pkg.replaceAll('.', '/'));
  for (const [name, schema] of selected) {
    const content = schema.enum
      ? 'public enum ' + name + ' {\n' + schema.enum.map(value =>
        '    @com.google.gson.annotations.SerializedName(' + JSON.stringify(value) + ') ' + value.toUpperCase()
      ).join(',\n') + '\n}'
      : 'public record ' + name + '(\n' + Object.entries(schema.properties).map(([key, field]) =>
        '    ' + javaType(field) + ' ' + key
      ).join(',\n') + ') {}';
    await emit(resolve(path, name + '.java'), '// Generated from OpenAPI. Do not edit.\npackage ' + pkg + ';\n\n' + content);
  }
} else if (format === 'typescript') {
  const definitions = selected.map(([name, schema]) => {
    const required = schema.required ?? [];
    let shape = schema.properties
      ? (schema['x-native-output'] ? 'z.object({\n' : 'z.strictObject({\n') + Object.entries(schema.properties).map(([key, field]) =>
        '  ' + key + ': ' + zod(field) + (required.includes(key) ? '' : '.optional()') + ','
      ).join('\n') + '\n})'
      : zod(schema);
    if (schema.oneOf) {
      const cases = schema.oneOf.map(choice => '(' + choice.required.map(key => 'value.' + key + ' !== undefined').join(' && ') + ')');
      shape += '.refine(value => [' + cases.join(', ') + '].filter(Boolean).length === 1, "Select exactly one alternative")';
    }
    if (schema.minProperties !== undefined)
      shape += '.refine(value => Object.keys(value).length >= ' + schema.minProperties + ', "Provide at least one field")';
    return 'export const ' + name + 'Schema = ' + shape + ';\nexport type ' + name + ' = z.infer<typeof ' + name + 'Schema>;';
  });
  await emit(destination, "// Generated from OpenAPI. Do not edit.\nimport * as z from 'zod/v4';\n\n" + definitions.join('\n\n'));
} else if (format === 'reference') {
  const lines = ['# 原版协议外壳', '', '由 OpenAPI 生成。'];
  for (const [name, schema] of selected) {
    lines.push('', '## ' + name, '');
    if (schema.enum) lines.push(schema.enum.map(value => '\x60' + value + '\x60').join('、'));
    else for (const [key, field] of Object.entries(schema.properties))
      lines.push('- ' + '\x60' + key + '\x60' + ' · ' + javaType(field) + ((schema.required ?? []).includes(key) ? '（必填）' : '（可选）'));
  }
  await emit(destination, lines.join('\n'));
} else throw new Error('Expected java, typescript or reference and an output path');
