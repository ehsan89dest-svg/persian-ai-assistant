#include <jni.h>
#include <llama.h>
#include <string>
#include <vector>
#include <mutex>
static llama_model *model=nullptr;
static std::mutex lock;
static std::string fromJava(JNIEnv* e,jbyteArray a){ auto n=e->GetArrayLength(a); std::string s(n,'\0'); e->GetByteArrayRegion(a,0,n,reinterpret_cast<jbyte*>(s.data())); return s; }
static jbyteArray toJava(JNIEnv* e,const std::string& s){ auto a=e->NewByteArray(s.size()); e->SetByteArrayRegion(a,0,s.size(),reinterpret_cast<const jbyte*>(s.data())); return a; }
extern "C" JNIEXPORT jboolean JNICALL Java_ir_persianassistant_LocalBrain_nativeLoad(JNIEnv* e,jobject,jbyteArray path){
 std::lock_guard<std::mutex> guard(lock); if(model)return true; llama_backend_init(); auto p=fromJava(e,path); auto mp=llama_model_default_params(); mp.n_gpu_layers=0; model=llama_model_load_from_file(p.c_str(),mp); return model!=nullptr;
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_ir_persianassistant_LocalBrain_nativeReply(JNIEnv* e,jobject,jbyteArray input){
 std::lock_guard<std::mutex> guard(lock); if(!model)return toJava(e,""); auto prompt=fromJava(e,input); auto vocab=llama_model_get_vocab(model);
 int n=-llama_tokenize(vocab,prompt.data(),prompt.size(),nullptr,0,true,true); if(n<=0||n>700)return toJava(e,""); std::vector<llama_token> t(n); if(llama_tokenize(vocab,prompt.data(),prompt.size(),t.data(),n,true,true)<0)return toJava(e,"");
 auto cp=llama_context_default_params(); cp.n_ctx=1024; cp.n_batch=128; cp.n_threads=4; cp.n_threads_batch=4; auto ctx=llama_init_from_model(model,cp); if(!ctx)return toJava(e,"");
 bool ok=true; for(int i=0;i<n;i+=128){int count=std::min(128,n-i); if(llama_decode(ctx,llama_batch_get_one(t.data()+i,count))!=0){ok=false;break;}}
 auto sampler=llama_sampler_chain_init(llama_sampler_chain_default_params()); llama_sampler_chain_add(sampler,llama_sampler_init_greedy()); std::string out;
 if(ok)for(int i=0;i<256;i++){auto token=llama_sampler_sample(sampler,ctx,-1); if(llama_vocab_is_eog(vocab,token))break; char buf[256]; int len=llama_token_to_piece(vocab,token,buf,sizeof(buf),0,true); if(len>0)out.append(buf,len); if(llama_decode(ctx,llama_batch_get_one(&token,1))!=0)break;}
 llama_sampler_free(sampler); llama_free(ctx); return toJava(e,out);
}
