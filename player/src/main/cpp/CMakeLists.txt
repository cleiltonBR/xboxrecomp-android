cmake_minimum_required(VERSION 3.22.1)
project(xboxrecomp_player LANGUAGES C CXX)

# O JNI do jogador NAO linka com o runtime: todos os simbolos do runtime
# (xbox_kernel_init, recomp_lookup, ...) sao resolvidos em tempo de
# execucao por dlopen("libgame.so")/dlsym em player_entry.cpp. Por isso
# este CMakeLists nao precisa do fonte do runtime nem de headers dele --
# o jogador compila sozinho e o mesmo .so serve a qualquer jogo.
add_library(player SHARED player_entry.cpp)
target_compile_features(player PRIVATE cxx_std_17)
target_compile_options(player PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(player PRIVATE android EGL GLESv3 log)
