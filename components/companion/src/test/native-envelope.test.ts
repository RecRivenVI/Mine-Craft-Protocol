import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer } from 'node:http';
import { resolve } from 'node:path';
import test from 'node:test';
import { Client } from '@modelcontextprotocol/client';
import { StdioClientTransport } from '@modelcontextprotocol/client/stdio';

test('generated MCP tools keep native data, a command failure component and the focus version', async () => {
  const revision = {epoch:'screen-lifetime', sequence:4};
  const component = {translate:'menu.singleplayer', with:[{text:'native'}]};
  const nativeError = {translate:'commands.setblock.failed'};
  const sent: {path:string; body:unknown}[] = [];
  const runtime = createServer(async (request, response) => {
    const parts:Buffer[] = [];
    for await (const part of request) parts.push(Buffer.from(part));
    const path = request.url ?? '';
    sent.push({path, body:parts.length ? JSON.parse(Buffer.concat(parts).toString('utf8')) : null});
    let value:unknown = {type:'session', protocolVersion:'v0', target:'1.21.1-neoforge'};
    if (path === '/v0/native/read') value = {
      minecraft:'1.21.1', kind:'screen', revision, offset:0, nextOffset:1,
      objects:[{identity:{handle:'slot'}, name:{component, rendered:'Singleplayer', unmapped:[]},
        onScreen:false, clipped:true, actions:['focus'], content:{id:'minecraft:stone', count:1}}]
    };
    if (path === '/v0/native/command') {
      response.statusCode = 422;
      value = {error:'unsupported', message:'Minecraft rejected the command', nativeMessage:nativeError, requestId:'command-id'};
    }
    if (path === '/v0/native/focus') value = {handle:'slot', focused:true, minecraft:'1.21.1'};
    response.setHeader('content-type', 'application/json');
    response.end(JSON.stringify(value));
  });
  runtime.listen(0, '127.0.0.1');
  await once(runtime, 'listening');
  const address = runtime.address();
  assert(address && typeof address !== 'string');
  const transport = new StdioClientTransport({command:process.execPath, args:[resolve('dist/index.js')],
    env:{...process.env, MCP_MINECRAFT_BASE_URL:'http://127.0.0.1:' + address.port, MCP_MINECRAFT_TOKEN:'native-test'}});
  const client = new Client({name:'native-envelope-test',version:'1.0.0'});
  try {
    await client.connect(transport);
    const read = await client.callTool({name:'minecraft_read_native',arguments:{kind:'screen'}});
    assert.notEqual(read.isError,true,JSON.stringify(read));
    const data = (read.structuredContent as {data:{objects:{name:{component:unknown};onScreen:boolean}[]}}).data;
    assert.deepEqual(data.objects[0]?.name.component, component);
    assert.equal(data.objects[0]?.onScreen,false);
    const focus = {handle:'slot',expectedRevision:revision};
    const focused = await client.callTool({name:'minecraft_focus_native_ui',arguments:focus});
    assert.notEqual(focused.isError,true,JSON.stringify(focused));
    assert.deepEqual(sent.at(-1),{path:'/v0/native/focus',body:focus});
    const command = await client.callTool({name:'minecraft_command_native',arguments:{command:'setblock 0 0 0 air',
      kind:'block',resource:{position:{x:0,y:0,z:0}},expectedRevision:revision}});
    assert.equal(command.isError,true);
    assert.deepEqual((command.structuredContent as {error:{nativeMessage:unknown}}).error.nativeMessage, nativeError);
    const count = sent.length;
    const invalid = await client.callTool({name:'minecraft_focus_native_ui',arguments:{handle:'slot'}});
    assert.equal(invalid.isError,true);
    const invalidMixed = await client.callTool({name:'minecraft_command_native',arguments:{
      command:'kill @s', direct:{health:2}, kind:'entity', resource:{uuid:'player'}, expectedRevision:revision
    }});
    assert.equal(invalidMixed.isError,true);
    const invalidFood = await client.callTool({name:'minecraft_command_native',arguments:{
      direct:{food:21}, kind:'entity', resource:{uuid:'player'}, expectedRevision:revision
    }});
    assert.equal(invalidFood.isError,true);
    assert.equal(sent.length,count);
  } finally {
    await client.close().catch(() => undefined);
    await new Promise<void>(done => runtime.close(() => done()));
  }
});
