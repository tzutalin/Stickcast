cmake_minimum_required(VERSION 3.22.1)
project(airplay C)

add_library(airplay SHARED bridge/airplay_jni.c)
