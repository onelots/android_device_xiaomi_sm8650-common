#include <memory>

namespace android {
class C2ParamReflector;

class FilterWrapper {
  public:
    std::shared_ptr<C2ParamReflector> getParamReflector();
};

// vendor libcodec2_hidl@1.0.so needs this symbol; the platform no longer
// exports it. A void stub left the return slot uninitialized, so the Dolby
// c2 store got a garbage shared_ptr and crashed in listComponents. Return an
// empty reflector like AOSP's FilterWrapperStub; the framework null-checks it.
std::shared_ptr<C2ParamReflector> FilterWrapper::getParamReflector() {
    return nullptr;
}
}  // namespace android
