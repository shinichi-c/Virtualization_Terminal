// Copyright 2026, The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

use std::fs::File;
use std::os::fd::{FromRawFd, IntoRawFd};
use std::sync::Arc;

use ash::vk::{ImageDrmFormatModifierExplicitCreateInfoEXT, SubresourceLayout as VkSubresourceLayout};
use rustix::mm::{MapFlags, ProtFlags, mmap, munmap};
use vulkano::device::DeviceOwned;
use vulkano::image::sys::{ImageCreateInfo, ImageMemory, RawImage};
use vulkano::image::view::{ImageView, ImageViewCreateInfo};
use vulkano::image::{
    ImageAccess, ImageAspect, ImageCreateFlags, ImageDimensions, ImageLayout, ImageTiling,
    ImageUsage,
};
use vulkano::memory::allocator::{
    MemoryAlloc, MemoryAllocator, MemoryUsage, StandardMemoryAllocator,
};
use vulkano::memory::{
    DedicatedAllocation, DeviceMemory, ExternalMemoryHandleType, ExternalMemoryHandleTypes,
    MemoryAllocateFlags, MemoryAllocateInfo, MemoryImportInfo,
};

use super::super::renderer::HostRenderer;
use super::super::surface::backing_store::{DelegateRendererBackingStore, DelegateRendererImage};
use crate::messages::WlBufferMapData;
use crate::renderer::error::RendererError;

const DRM_FORMAT_MOD_INVALID: u64 = 0x00ff_ffff_ffff_ffff;
const DRM_FORMAT_ARGB8888: u32 = 0x3432_5241;
const DRM_FORMAT_ABGR8888: u32 = 0x3432_4241;

fn drm_has_alpha(fourcc: u32) -> bool {
    fourcc == DRM_FORMAT_ARGB8888 || fourcc == DRM_FORMAT_ABGR8888
}

fn try_import_vulkan_dmabuf(
    allocator: &Arc<StandardMemoryAllocator>,
    buffer_map: &WlBufferMapData,
) -> Result<(Arc<DelegateRendererImage>, Arc<ImageView<DelegateRendererImage>>), RendererError> {
    let dmabuf = buffer_map
        .info
        .dmabuf
        .as_ref()
        .ok_or_else(|| RendererError::GenericFailure("Missing dmabuf metadata".to_string()))?;

    let device = allocator.device().clone();
    if !device.enabled_extensions().khr_external_memory_fd
        || !device.enabled_extensions().ext_external_memory_dma_buf
    {
        return Err(RendererError::GenericFailure(
            "Device lacks external_memory_fd / external_memory_dma_buf".to_string(),
        ));
    }

    let width: u32 = dmabuf.width.try_into()?;
    let height: u32 = dmabuf.height.try_into()?;
    let vk_format = HostRenderer::vk_format_for_drm(dmabuf.format);

    let use_drm_mod = dmabuf.modifier != DRM_FORMAT_MOD_INVALID
        && device.enabled_extensions().ext_image_drm_format_modifier
        && !dmabuf.planes.is_empty();

    let mut _layouts_keepalive: Vec<VkSubresourceLayout> = Vec::new();
    let (tiling, drm_mod_info) = if use_drm_mod {
        _layouts_keepalive = dmabuf
            .planes
            .iter()
            .map(|p| VkSubresourceLayout {
                offset: p.offset as u64,
                size: 0,
                row_pitch: p.stride as u64,
                array_pitch: 0,
                depth_pitch: 0,
            })
            .collect();
        (
            ImageTiling::DrmFormatModifier,
            Some(
                ImageDrmFormatModifierExplicitCreateInfoEXT::builder()
                    .drm_format_modifier(dmabuf.modifier)
                    .plane_layouts(&_layouts_keepalive)
                    .build(),
            ),
        )
    } else if dmabuf.modifier == 0 {
        (ImageTiling::Linear, None)
    } else {
        (ImageTiling::Optimal, None)
    };

    let raw_image = RawImage::new(
        device.clone(),
        ImageCreateInfo {
            flags: ImageCreateFlags::empty(),
            dimensions: ImageDimensions::Dim2d { width, height, array_layers: 1 },
            format: Some(vk_format),
            usage: ImageUsage::SAMPLED,
            tiling,
            initial_layout: ImageLayout::Undefined,
            external_memory_handle_types: ExternalMemoryHandleTypes::DMA_BUF,
            image_drm_format_modifier_create_info: drm_mod_info,
            ..Default::default()
        },
    )?;

    let requirements = raw_image.memory_requirements()[0];
    let memory_type_index = allocator
        .find_memory_type_index(requirements.memory_type_bits, MemoryUsage::DeviceOnly.into())
        .ok_or_else(|| {
            RendererError::GenericFailure("No suitable memory type for dma_buf".to_string())
        })?;

    let cloned_fd = buffer_map
        .fd
        .try_clone()
        .map_err(|e| RendererError::GenericFailure(format!("Failed to dup dmabuf fd: {e}")))?;
    let file = unsafe { File::from_raw_fd(cloned_fd.into_raw_fd()) };

    let memory = unsafe {
        DeviceMemory::import(
            device,
            MemoryAllocateInfo {
                allocation_size: requirements.layout.size(),
                memory_type_index,
                dedicated_allocation: Some(DedicatedAllocation::Image(&raw_image)),
                export_handle_types: ExternalMemoryHandleTypes::empty(),
                flags: MemoryAllocateFlags::empty(),
                ..Default::default()
            },
            MemoryImportInfo::Fd {
                handle_type: ExternalMemoryHandleType::DmaBuf,
                file,
            },
        )
    }
    .map_err(|e| RendererError::GenericFailure(format!("DeviceMemory::import failed: {e}")))?;

    let mem_alloc = MemoryAlloc::new(memory).map_err(|e| {
        RendererError::GenericFailure(format!("MemoryAlloc::new failed: {e:?}"))
    })?;

    let vk_image = unsafe { raw_image.bind_memory_unchecked([mem_alloc]) }
        .map_err(|(err, _, _)| err)?;

    let image = Arc::new(DelegateRendererImage {
        inner: Arc::new(vk_image),
        layout_initialized: std::sync::atomic::AtomicBool::new(false),
    });
    let image_view = ImageView::new(image.clone(), ImageViewCreateInfo::from_image(image.as_ref()))
        .map_err(|err| RendererError::VulkanValidationError(err.to_string()))?;

    Ok((image, image_view))
}

fn fallback_mmap_copy(
    backing: &DelegateRendererBackingStore,
    buffer_map: &WlBufferMapData,
) -> Result<(), RendererError> {
    let dmabuf = buffer_map
        .info
        .dmabuf
        .as_ref()
        .ok_or_else(|| RendererError::GenericFailure("Missing dmabuf metadata".to_string()))?;
    let plane = dmabuf
        .planes
        .first()
        .ok_or_else(|| RendererError::GenericFailure("Missing dmabuf plane 0".to_string()))?;

    let stride: usize = plane.stride.try_into()?;
    let height: usize = dmabuf.height.try_into()?;
    let width: usize = dmabuf.width.try_into()?;
    let offset: usize = plane.offset.try_into()?;
    let length = stride
        .checked_mul(height)
        .ok_or_else(|| RendererError::GenericFailure("Buffer size overflow".to_string()))?;

    let inner_image = backing.image().1.inner().image.clone();
    let (dest_width, dest_height) = match inner_image.dimensions() {
        ImageDimensions::Dim2d { width, height, .. } => (width as usize, height as usize),
        _ => return Err(RendererError::GenericFailure("Unsupported image dimensions".to_string())),
    };
    if width > dest_width || height > dest_height {
        return Err(RendererError::GenericFailure(
            "Dmabuf dimensions exceed backing store".to_string(),
        ));
    }

    let layout = inner_image.subresource_layout(ImageAspect::Color, 0, 0)?;
    let dest_pitch: usize = layout.row_pitch as usize;

    let source_ptr = unsafe {
        mmap(
            std::ptr::null_mut(),
            length,
            ProtFlags::READ,
            MapFlags::SHARED,
            &buffer_map.fd,
            offset.try_into()?,
        )
    }
    .map_err(|errno| RendererError::GenericFailure(format!("dmabuf mmap failure: {errno}")))?;

    if let ImageMemory::Normal(resource_memory) = inner_image.memory() {
        if let Some(dest_ptr) = resource_memory.first().and_then(|m| m.mapped_ptr()) {
            let mut src: *const u32 = source_ptr.cast();
            let mut dst: *mut u32 = dest_ptr.as_ptr().cast();
            for _ in 0..height {
                unsafe {
                    dst.copy_from(src, width);
                    dst = dst.byte_add(dest_pitch);
                    src = src.byte_add(stride);
                }
            }
        }
    }

    let _ = unsafe { munmap(source_ptr, length) };
    Ok(())
}

pub fn import_buffer(
    allocator: &Arc<StandardMemoryAllocator>,
    backing: &mut DelegateRendererBackingStore,
    buffer_map: &mut WlBufferMapData,
) -> Result<(), RendererError> {
    let dmabuf = buffer_map
        .info
        .dmabuf
        .as_ref()
        .ok_or_else(|| RendererError::GenericFailure("Missing dmabuf metadata".to_string()))?;
    let width = dmabuf.width;
    let height = dmabuf.height;
    let has_alpha = drm_has_alpha(dmabuf.format);

    if let Some((image, image_view)) = &buffer_map.cached_dmabuf_image {
        backing.set_imported_image(image.clone(), image_view.clone(), width, height, has_alpha);
        return Ok(());
    }

    match try_import_vulkan_dmabuf(allocator, buffer_map) {
        Ok((image, image_view)) => {
            buffer_map.cached_dmabuf_image = Some((image.clone(), image_view.clone()));
            backing.set_imported_image(image, image_view, width, height, has_alpha);
            Ok(())
        }
        Err(vk_err) => {
            log::warn!("Vulkan dma_buf import failed ({vk_err}); trying mmap fallback");
            fallback_mmap_copy(backing, buffer_map)
        }
    }
}
