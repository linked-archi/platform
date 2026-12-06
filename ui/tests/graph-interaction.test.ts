import { expect, it } from 'vitest';
import { separateBoxes, searchGraphNodes, projectGraph } from '@linked.archi/graph-core';
it('separates coincident and mixed-size node bodies without mutating layout input', () => {
  const input = Array.from({length:100},(_,i)=>({id:String(i),x:0,y:0,width:i%3===0?176:42,height:i%3===0?68:42}));
  const result = separateBoxes(input);
  expect(input.every(b=>b.x===0&&b.y===0)).toBe(true);
  for(let i=0;i<result.length;i++)for(let j=i+1;j<result.length;j++){
    const a=result[i],b=result[j]; expect(Math.abs(a.x-b.x)>=(a.width+b.width)/2+15.99||Math.abs(a.y-b.y)>=(a.height+b.height)/2+15.99).toBe(true);
  }
  expect(result).toEqual(separateBoxes(input));
});
it('leaves non-overlapping/manual positions unchanged',()=>{
  const boxes=[{id:'a',x:0,y:0,width:100,height:50},{id:'b',x:400,y:200,width:100,height:50}];expect(separateBoxes(boxes)).toEqual(boxes);
});
it('finds loaded entities by tokens, type and exact IRI; ranks exact names and disambiguates duplicates',()=>{
  const nodes=[{iri:'urn:one',label:'Café portal',type:'Application',description:''},{iri:'urn:two',label:'Portal',type:'Capability',description:''},{iri:'urn:three',label:'Portal',type:'Application',description:''}];
  expect(searchGraphNodes(nodes,'portal').map(n=>n.iri)).toEqual(['urn:three','urn:two','urn:one']);
  expect(searchGraphNodes(nodes,'cafe app').map(n=>n.iri)).toEqual(['urn:one']);
  const data = { nodes, edges: [], evidence: { datasetId: 'example', revision: 'v1', synthetic: true, truncated: false, warnings: [] } };
  expect(projectGraph(data, { search: 'cafe app' }).nodes.map(n => n.iri)).toEqual(['urn:one']);
  expect(projectGraph(data, { search: '' }).nodes).toHaveLength(3);
  expect(searchGraphNodes(nodes,'urn:two').map(n=>n.iri)).toEqual(['urn:two']);
  expect(searchGraphNodes(nodes,'missing')).toEqual([]);expect(searchGraphNodes(nodes,'')).toEqual([]);
});
