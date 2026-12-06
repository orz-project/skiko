#ifdef SK_DIRECT3D
#include <Windows.h>
#include <d3d12.h>
#include <dxgi1_4.h>
#include <wrl/client.h>
#include "jni_helpers.h"

extern "C" {

JNIEXPORT jint JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nGetAdapterLuidLow(
    JNIEnv*, jclass, jlong adapterPtr) {
    auto* adapter = fromJavaPointer<IDXGIAdapter1*>(adapterPtr);
    if (!adapter) return 0;
    DXGI_ADAPTER_DESC1 desc = {};
    if (FAILED(adapter->GetDesc1(&desc))) return 0;
    return static_cast<jint>(desc.AdapterLuid.LowPart);
}

JNIEXPORT jint JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nGetAdapterLuidHigh(
    JNIEnv*, jclass, jlong adapterPtr) {
    auto* adapter = fromJavaPointer<IDXGIAdapter1*>(adapterPtr);
    if (!adapter) return 0;
    DXGI_ADAPTER_DESC1 desc = {};
    if (FAILED(adapter->GetDesc1(&desc))) return 0;
    return static_cast<jint>(desc.AdapterLuid.HighPart);
}

JNIEXPORT void JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nAddRefComObject(
    JNIEnv*, jclass, jlong comPtr) {
    auto* obj = fromJavaPointer<IUnknown*>(comPtr);
    if (obj) obj->AddRef();
}

JNIEXPORT void JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nReleaseComObject(
    JNIEnv*, jclass, jlong comPtr) {
    auto* obj = fromJavaPointer<IUnknown*>(comPtr);
    if (obj) obj->Release();
}

JNIEXPORT jboolean JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nIsDeviceRemoved(
    JNIEnv*, jclass, jlong devicePtr) {
    auto* device = fromJavaPointer<ID3D12Device*>(devicePtr);
    if (!device) return JNI_TRUE;
    return FAILED(device->GetDeviceRemovedReason()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nOpenSharedTexture(
    JNIEnv*, jclass, jlong devicePtr, jlong ntHandle) {
    auto* device = fromJavaPointer<ID3D12Device*>(devicePtr);
    HANDLE handle = reinterpret_cast<HANDLE>(static_cast<uintptr_t>(ntHandle));
    if (!device || !handle) return 0;
    Microsoft::WRL::ComPtr<ID3D12Resource> resource;
    if (FAILED(device->OpenSharedHandle(handle, IID_PPV_ARGS(&resource)))) {
        return 0;
    }
    const auto description = resource->GetDesc();
    if (description.Dimension != D3D12_RESOURCE_DIMENSION_TEXTURE2D ||
        !(description.Flags & D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS)) {
        return 0;
    }
    return toJavaPointer(resource.Detach());
}

JNIEXPORT jlong JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nCreateSharedTexture(
    JNIEnv* env, jclass, jlong devicePtr, jint width, jint height, jint dxgiFormat, jlongArray ntHandleOut) {
    auto* device = fromJavaPointer<ID3D12Device*>(devicePtr);
    if (!device || width <= 0 || height <= 0) return 0;

    D3D12_HEAP_PROPERTIES heap = {};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;
    heap.CreationNodeMask = 1;
    heap.VisibleNodeMask = 1;

    D3D12_RESOURCE_DESC description = {};
    description.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    description.Width = static_cast<UINT64>(width);
    description.Height = static_cast<UINT>(height);
    description.DepthOrArraySize = 1;
    description.MipLevels = 1;
    description.Format = static_cast<DXGI_FORMAT>(dxgiFormat);
    description.SampleDesc.Count = 1;
    description.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN;
    description.Flags = D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET | D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS;

    Microsoft::WRL::ComPtr<ID3D12Resource> resource;
    if (FAILED(device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_SHARED, &description,
                                               D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&resource)))) {
        return 0;
    }

    HANDLE handle = nullptr;
    if (FAILED(device->CreateSharedHandle(resource.Get(), nullptr, GENERIC_ALL, nullptr, &handle))) {
        return 0;
    }
    const jlong value = toJavaPointer(handle);
    env->SetLongArrayRegion(ntHandleOut, 0, 1, &value);
    if (env->ExceptionCheck()) {
        CloseHandle(handle);
        return 0;
    }
    return toJavaPointer(resource.Detach());
}

JNIEXPORT void JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nCloseSharedHandle(
    JNIEnv*, jclass, jlong handle) {
    CloseHandle(fromJavaPointer<HANDLE>(handle));
}

JNIEXPORT jlong JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nOpenSharedFence(
    JNIEnv*, jclass, jlong devicePtr, jlong ntHandle) {
    auto* device = fromJavaPointer<ID3D12Device*>(devicePtr);
    HANDLE handle = reinterpret_cast<HANDLE>(static_cast<uintptr_t>(ntHandle));
    if (!device || !handle) return 0;
    Microsoft::WRL::ComPtr<ID3D12Fence> fence;
    if (FAILED(device->OpenSharedHandle(handle, IID_PPV_ARGS(&fence)))) {
        return 0;
    }
    return toJavaPointer(fence.Detach());
}

JNIEXPORT jboolean JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nQueueWaitFence(
    JNIEnv*, jclass, jlong queuePtr, jlong fencePtr, jlong value) {
    auto* queue = fromJavaPointer<ID3D12CommandQueue*>(queuePtr);
    auto* fence = fromJavaPointer<ID3D12Fence*>(fencePtr);
    if (!queue || !fence) return JNI_FALSE;
    return SUCCEEDED(queue->Wait(fence, static_cast<UINT64>(value))) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nQueueSignalFence(
    JNIEnv*, jclass, jlong queuePtr, jlong fencePtr, jlong value) {
    auto* queue = fromJavaPointer<ID3D12CommandQueue*>(queuePtr);
    auto* fence = fromJavaPointer<ID3D12Fence*>(fencePtr);
    if (!queue || !fence) return JNI_FALSE;
    return SUCCEEDED(queue->Signal(fence, static_cast<UINT64>(value))) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL Java_org_jetbrains_skiko_gpu_GpuHostContextKt_nGetFenceCompletedValue(
    JNIEnv*, jclass, jlong fencePtr) {
    auto* fence = fromJavaPointer<ID3D12Fence*>(fencePtr);
    if (!fence) return 0;
    return static_cast<jlong>(fence->GetCompletedValue());
}

} // extern "C"
#endif // SK_DIRECT3D
