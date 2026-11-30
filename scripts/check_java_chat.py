"""Zero paid calls. Exercise Java offline conversation through its public HTTP route."""
import json
import subprocess
import os,sys
from pathlib import Path
from uuid import uuid4
from urllib.request import Request,urlopen
from urllib.error import HTTPError

base=os.getenv('CINEAGENT_TEST_BASE','http://127.0.0.1:18080')
def call(path,body,token=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    request=Request(base+path,data=json.dumps(body).encode(),headers=headers)
    try:
        with urlopen(request,timeout=35) as response:
            return response.status,json.load(response)
    except HTTPError as error:
        return error.code,json.load(error)

_,guest=call('/api/chat/guest',{})
token=guest['access_token']
from base64 import urlsafe_b64decode
payload=token.split('.')[1]
owner='guest:'+json.loads(urlsafe_b64decode(payload+'='*(-len(payload)%4)))['sub']
try:
    body={'message':'想看悬疑，不要恐怖，最多两小时','mode':'offline','request_id':str(uuid4())}
    status,first=call('/api/chat/message',body,token)
    assert status==200,(status,first.get('detail'))
    assert first['versions']['agent']=='java-offline-v1'
    assert first['items'] and first['constraints']['max_runtime']==120
    assert 'Horror' in first['constraints']['exclude_genres']
    assert call('/api/chat/message',body,token)==(200,first)
    assert call('/api/chat/message',dict(body,message='不同请求'),token)[0]==409
    second_body={'message':'第一部看过，换一部','mode':'offline','request_id':str(uuid4()),'conversation_id':first['conversation_id']}
    status,second=call('/api/chat/message',second_body,token)
    assert status==200,(status,second.get('detail'))
    assert second['turn']==2 and first['items'][0]['movie_id'] in second['constraints']['exclude_ids']
    assert all(x['movie_id']!=first['items'][0]['movie_id'] for x in second['items'])
    _,other=call('/api/chat/guest',{})
    assert call('/api/chat/message',second_body,other['access_token'])[0]==404
    assert call('/api/chat/compute',{},token)[0]==403
    memory={'message':'记住，我以后不要恐怖片','mode':'offline','request_id':str(uuid4())}
    status,remembered=call('/api/chat/message',memory,token)
    assert status==200 and remembered['memory_proposals_saved']==1
    next_chat={'message':'想看悬疑片','mode':'offline','request_id':str(uuid4())}
    status,next_result=call('/api/chat/message',next_chat,token)
    assert status==200 and 'Horror' in next_result['constraints']['exclude_genres']
    status,disabled=call('/api/chat/message',dict(next_chat,use_memory=False,request_id=str(uuid4())),token)
    assert status==200 and 'Horror' not in disabled['constraints']['exclude_genres']
    def get_preferences(who):
        req=Request(base+'/api/chat/preferences',headers={'Authorization':'Bearer '+who})
        with urlopen(req,timeout=8) as response:return json.load(response)['items']
    pref=get_preferences(token)[0]
    assert pref['value']=='Horror'
    revoke='/api/chat/preferences/'+pref['id']+'/revoke'
    assert call(revoke,{},other['access_token'])[0]==404
    assert call(revoke,{},token)==(200,{'revoked':True})
    assert get_preferences(token)==[]
    mid=second['items'][0]['movie_id']
    feedback={'request_id':str(uuid4()),'conversation_id':second['conversation_id'],'movie_id':mid,'kind':'seen'}
    assert call('/api/chat/feedback',feedback,token)==(200,{'saved':True,'replayed':False})
    assert call('/api/chat/feedback',feedback,token)==(200,{'saved':True,'replayed':True})
    for endpoint in ['/api/chat/preferences/'+pref['id'],'/api/chat/conversations/'+first['conversation_id']]:
        req=Request(base+endpoint,method='DELETE',headers={'Authorization':'Bearer '+token})
        with urlopen(req,timeout=8) as response:assert json.load(response)['deleted']
    assert call('/api/chat/message',dict(second_body,request_id=str(uuid4())),token)[0]==404
    if '--live' in sys.argv:
        status,live=call('/api/chat/message',{'message':'想看悬疑电影，不要恐怖片，两小时以内。',
            'mode':'deepseek','request_id':str(uuid4())},token)
        provider_calls=sum(t.get('tool')=='llm' for t in live.get('trace',[]))
        print('Live Java:',status,live.get('mode'),provider_calls,len(live.get('items',[])),live.get('degradation'))
        assert status==200 and live['mode']=='deepseek_tools' and 1<=provider_calls<=2
    print('Java memory: stored preference, cross-session reuse and memory-disabled control passed')
    print('Java offline chat: constraints, replay, conflicting replay, multi-turn feedback, ownership and bridge protection passed')
finally:
    docker=Path(os.environ['LOCALAPPDATA'])/'Programs/DockerDesktop/resources/bin/docker.exe'
    cleanup="""import sys
from sqlalchemy import delete
from app.database import SessionLocal
from app.cineagent.models import Conversation,Turn,RequestRecord,Feedback,Preference,PreferenceAudit
with SessionLocal.begin() as db:
    for model in [Feedback,RequestRecord,Turn,PreferenceAudit,Preference,Conversation]:
        db.execute(delete(model).where(model.owner==sys.argv[1]))
"""
    subprocess.run([str(docker),'exec','cineagent-backend-1','python','-c',cleanup,owner],check=True)


