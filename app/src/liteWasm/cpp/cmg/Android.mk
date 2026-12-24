LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := yspcmg
LOCAL_SRC_FILES := \
    cmg_decryptor.c \
    generated_cmg/cmg_wasm.c \
    cmg-rt/wasm-rt-impl.c
LOCAL_C_INCLUDES := \
    $(LOCAL_PATH)/generated_cmg \
    $(LOCAL_PATH)/cmg-rt
LOCAL_CFLAGS := -O3 -DNDEBUG -std=c99 -fvisibility=hidden \
    -DWASM_RT_MEMCHECK_SIGNAL_HANDLER=0 \
    -Dinit=cmg_module_init \
    -Dwasm_rt_allocate_memory=cmg_wasm_rt_allocate_memory \
    -Dwasm_rt_allocate_table=cmg_wasm_rt_allocate_table \
    -Dwasm_rt_call_stack_depth=cmg_wasm_rt_call_stack_depth \
    -Dwasm_rt_grow_memory=cmg_wasm_rt_grow_memory \
    -Dwasm_rt_register_func_type=cmg_wasm_rt_register_func_type \
    -Dwasm_rt_trap=cmg_wasm_rt_trap \
    -Dg_jmp_buf=cmg_wasm_g_jmp_buf \
    -Dg_saved_call_stack_depth=cmg_wasm_g_saved_call_stack_depth \
    -Dg_func_types=cmg_wasm_g_func_types \
    -Dg_func_type_count=cmg_wasm_g_func_type_count
LOCAL_ARM_MODE := arm
LOCAL_LDLIBS := -llog -lm
include $(BUILD_SHARED_LIBRARY)
