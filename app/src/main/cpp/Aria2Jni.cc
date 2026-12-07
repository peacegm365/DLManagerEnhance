#include "base/Text.h"
#include "bt/BtTask.h"
#include "core/Engine.h"
#include "core/Factory.h"
#include "rpc/Dispatcher.h"

#include <android/log.h>
#include <boost/asio/post.hpp>
#include <curl/curl.h>
#include <jni.h>

#include <chrono>
#include <future>
#include <stdexcept>
#include <thread>

namespace {
// One engine per provider process. The Engine and its handlers live on the
// control thread; the JNI caller only posts requests and receives strings.
class Runtime {
public:
  Runtime()
      : engine_(options()), dispatch_(engine_)
  {
    aria2::installFollower(engine_);
    aria2::rpc::registerMethods(dispatch_, engine_);
    dispatch_.add("dlmen.torrentMetadata", [this](boost::json::array& params) -> boost::json::value {
      const auto task = engine_.find(params.at(0).as_string());
      const auto* torrent = dynamic_cast<const aria2::bt::BtTask*>(task.get());
      if (!torrent) throw std::invalid_argument("not a torrent task");
      const auto bytes = torrent->torrentMetadata();
      return boost::json::string(aria2::text::base64Encode(bytes));
    });
    dispatch_.add("dlmen.retryDownload", [this](boost::json::array& params) -> boost::json::value {
      const auto task = engine_.find(params.at(0).as_string());
      if (!task || task->state() != aria2::TaskState::Error) {
        throw std::invalid_argument("not a failed download");
      }
      engine_.requeue(task);
      return "OK";
    });
    thread_ = std::thread([this] {
      try {
        engine_.run();
      }
      catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, "DLM-Native", "engine stopped: %s", e.what());
      }
    });
  }

  std::string request(std::string body)
  {
    auto reply = std::make_shared<std::promise<std::string>>();
    auto result = reply->get_future();
    boost::asio::post(engine_.io(), [this, body = std::move(body), reply] {
      try {
        dispatch_.handle(body, [reply](std::string value) {
          reply->set_value(std::move(value));
        });
      }
      catch (...) {
        reply->set_exception(std::current_exception());
      }
    });
    if (result.wait_for(std::chrono::seconds(5)) != std::future_status::ready) {
      throw std::runtime_error("aria2-next control request timed out");
    }
    return result.get();
  }

private:
  static std::shared_ptr<aria2::Options> options()
  {
    if (curl_global_init(CURL_GLOBAL_DEFAULT) != CURLE_OK) {
      throw std::runtime_error("cannot initialize libcurl");
    }
    auto opts = std::make_shared<aria2::Options>();
    // This flag keeps Engine::schedule alive when idle. No rpc::Server is
    // constructed: requests are dispatched in memory and never open a port.
    opts->set("enable-rpc", "true");
    return opts;
  }

  aria2::Engine engine_;
  aria2::rpc::Dispatcher dispatch_;
  std::thread thread_;
};
} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_dlmanager_enhance_engine_Aria2Native_dispatch(JNIEnv* env, jobject, jbyteArray input)
{
  if (!input) return nullptr;
  try {
    std::string body(static_cast<size_t>(env->GetArrayLength(input)), '\0');
    env->GetByteArrayRegion(input, 0, static_cast<jsize>(body.size()),
                            reinterpret_cast<jbyte*>(body.data()));
    if (env->ExceptionCheck()) return nullptr;
    // Process lifetime, not a Kotlin class-loader lifetime. Never destruct a
    // running Engine from an LSPosed reload or from an arbitrary Java thread.
    static auto* runtime = new Runtime();
    const auto output = runtime->request(std::move(body));
    auto bytes = env->NewByteArray(static_cast<jsize>(output.size()));
    if (bytes) {
      env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(output.size()),
                              reinterpret_cast<const jbyte*>(output.data()));
    }
    return bytes;
  }
  catch (const std::exception& e) {
    if (auto cls = env->FindClass("java/lang/IllegalStateException")) {
      env->ThrowNew(cls, e.what());
    }
    return nullptr;
  }
}
