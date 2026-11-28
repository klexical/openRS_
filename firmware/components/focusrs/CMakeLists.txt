idf_component_register(
    SRCS "focusrs.c" "focusrs_nvs.c" "focusrs_uds.c" "focusrs_esc_plan.c"
    INCLUDE_DIRS "."
    REQUIRES nvs_flash driver log freertos
)

# Format mismatches stay errors in openRS code (the build relaxes them for upstream only, apply_patches.py fix 5).
target_compile_options(${COMPONENT_LIB} PRIVATE -Werror=format)
