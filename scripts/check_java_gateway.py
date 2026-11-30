import os
import json,re
from urllib.request import urlopen,Request
base=os.getenv('CINEAGENT_TEST_BASE','http://127.0.0.1:18080')
def read(path):
    with urlopen(base+path,timeout=8) as r:return r.read(),r.headers.get_content_type()
assert json.loads(read('/health')[0])['service']=='cineagent-java'
for path in ['/','/chat','/movie/318','/library']:
    data,typ=read(path)
    assert typ=='text/html' and b'id="app"' in data,path
scripts=re.findall(rb'<script[^>]*src="(/assets/[^"]+)"',data)
assert scripts
for asset in scripts:
    payload,typ=read(asset.decode())
    assert payload and 'javascript' in typ,(asset,typ)
assert json.loads(read('/api/movies/318')[0])['movie_id']==318
req=Request(base+'/api/chat/guest',data=b'{}',headers={'Content-Type':'application/json'})
with urlopen(req,timeout=8) as r:assert 'access_token' in json.load(r)
print('Java gateway: Vue routes, JavaScript assets, movie API and compatible guest route passed')
