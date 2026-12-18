import os, tempfile
from fastapi.testclient import TestClient
from PIL import Image
import io
os.environ['DATABASE_PATH']=tempfile.mktemp(suffix='.db')
os.environ['AI_PROVIDER']='demo'
from app.main import app
client=TestClient(app)
def jpg():
 b=io.BytesIO(); Image.new('RGB',(640,480),(120,120,120)).save(b,format='JPEG'); return b.getvalue()
def test_health_and_pwa():
 assert client.get('/api/health').json()['status']=='ok'
 assert client.get('/').status_code==200
 assert client.get('/manifest.webmanifest').status_code==200
 assert client.get('/sw.js').status_code==200
def test_create_analyze_and_decide():
 i=client.post('/api/inspections',json={'label':'test'}).json()['inspection_id']
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'RGB','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==200, r.text
 d=r.json(); assert d['provider']=='demo' and len(d['result']['findings'])==1
 q=client.post(f"/api/analyses/{d['analysis_id']}/decisions",json={'finding_index':0,'decision':'confirmed'})
 assert q.status_code==200 and q.json()['status']=='saved'
 assert len(client.get(f'/api/inspections/{i}/history').json())==1
def test_invalid_mode_and_image():
 i=client.post('/api/inspections',json={'label':'test'}).json()['inspection_id']
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'IR','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==422
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'RGB','panel_code':'hood'},files={'image':('x.txt',b'not-image','text/plain')})
 assert r.status_code==415
def test_unknown_inspection():
 r=client.post('/api/inspections/not-real/analyze',data={'mode':'RGB','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==404
def test_access_code_guard(monkeypatch):
 monkeypatch.setenv('APP_ACCESS_CODE','test-secret')
 r=client.post('/api/inspections',json={'label':'locked'})
 assert r.status_code==401
 r=client.post('/api/inspections',json={'label':'unlocked'},headers={'X-App-Access':'test-secret'})
 assert r.status_code==200
 monkeypatch.delenv('APP_ACCESS_CODE')
def test_gemini_provider_requires_key(monkeypatch):
 import app.main as m
 monkeypatch.setattr(m,'PROVIDER','gemini')
 monkeypatch.setattr(m,'API_KEY','')
 i=client.post('/api/inspections',json={'label':'no-key'}).json()['inspection_id']
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'RGB','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==503 and r.json()['detail']=='GEMINI_API_KEY_NOT_CONFIGURED'
 monkeypatch.setattr(m,'PROVIDER','demo')
def test_gemini_interactions_adapter_contract(monkeypatch):
 import app.main as m
 captured={}
 class FakeResponse:
  status_code=200
  def json(self):
   return {'steps':[{'type':'model_output','content':[{'type':'text','text':'{"overall_status":"no_observation","image_quality":"acceptable","overall_observation_fa":"موردی دیده نشد","findings":[]}'}]}]}
 class FakeClient:
  def __init__(self,*args,**kwargs): pass
  async def __aenter__(self): return self
  async def __aexit__(self,*args): return False
  async def post(self,url,json,headers):
   captured.update({'url':url,'json':json,'headers':headers})
   return FakeResponse()
 monkeypatch.setattr(m,'PROVIDER','gemini')
 monkeypatch.setattr(m,'API_KEY','unit-test-key')
 monkeypatch.setattr(m.httpx,'AsyncClient',FakeClient)
 i=client.post('/api/inspections',json={'label':'gemini-contract'}).json()['inspection_id']
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'UV365','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==200, r.text
 assert captured['url'].endswith('/v1beta/interactions')
 assert captured['headers']['x-goog-api-key']=='unit-test-key'
 assert captured['json']['model']==m.MODEL
 assert captured['json']['store'] is False
 assert captured['json']['input'][1]['type']=='image'
 assert captured['json']['input'][1]['mime_type']=='image/jpeg'
 assert r.json()['result']['overall_status']=='no_observation'
 monkeypatch.setattr(m,'PROVIDER','demo')
def test_cloudflare_workers_ai_adapter_contract(monkeypatch):
 import app.main as m
 captured={}
 class FakeResponse:
  status_code=200
  def json(self):
   return {'success':True,'result':{'response':'{"overall_status":"no_observation","image_quality":"acceptable","overall_observation_fa":"موردی دیده نشد","findings":[]}'} }
 class FakeClient:
  def __init__(self,*args,**kwargs): pass
  async def __aenter__(self): return self
  async def __aexit__(self,*args): return False
  async def post(self,url,json,headers):
   captured.update({'url':url,'json':json,'headers':headers})
   return FakeResponse()
 monkeypatch.setattr(m,'PROVIDER','cloudflare')
 monkeypatch.setattr(m,'CF_ACCOUNT_ID','account-test')
 monkeypatch.setattr(m,'CF_API_TOKEN','token-test')
 monkeypatch.setattr(m.httpx,'AsyncClient',FakeClient)
 i=client.post('/api/inspections',json={'label':'cf-contract'}).json()['inspection_id']
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'UV365','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==200, r.text
 assert '/ai/run/@cf/meta/llama-3.2-11b-vision-instruct' in captured['url']
 assert captured['headers']['Authorization']=='Bearer token-test'
 assert captured['json']['image'].startswith('data:image/jpeg;base64,')
 assert r.json()['provider']=='cloudflare'
 assert r.json()['result']['overall_status']=='no_observation'
 monkeypatch.setattr(m,'PROVIDER','demo')
def test_cloudflare_provider_requires_credentials(monkeypatch):
 import app.main as m
 monkeypatch.setattr(m,'PROVIDER','cloudflare')
 monkeypatch.setattr(m,'CF_ACCOUNT_ID','')
 monkeypatch.setattr(m,'CF_API_TOKEN','')
 i=client.post('/api/inspections',json={'label':'no-cloudflare-creds'}).json()['inspection_id']
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'RGB','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==503 and r.json()['detail']=='CLOUDFLARE_CREDENTIALS_NOT_CONFIGURED'
 monkeypatch.setattr(m,'PROVIDER','demo')
def test_cloudflare_invalid_json_schema_is_rejected(monkeypatch):
 import app.main as m
 class FakeResponse:
  status_code=200
  def json(self): return {'success':True,'result':{'response':'{"overall_status":"bad","findings":[]}'} }
 class FakeClient:
  def __init__(self,*args,**kwargs): pass
  async def __aenter__(self): return self
  async def __aexit__(self,*args): return False
  async def post(self,*args,**kwargs): return FakeResponse()
 monkeypatch.setattr(m,'PROVIDER','cloudflare'); monkeypatch.setattr(m,'CF_ACCOUNT_ID','id'); monkeypatch.setattr(m,'CF_API_TOKEN','token'); monkeypatch.setattr(m.httpx,'AsyncClient',FakeClient)
 i=client.post('/api/inspections',json={'label':'bad-json'}).json()['inspection_id']
 r=client.post(f'/api/inspections/{i}/analyze',data={'mode':'RGB','panel_code':'hood'},files={'image':('x.jpg',jpg(),'image/jpeg')})
 assert r.status_code==502 and r.json()['detail']=='AI_OUTPUT_INVALID'
 monkeypatch.setattr(m,'PROVIDER','demo')
